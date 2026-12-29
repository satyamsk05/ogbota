package com.personalcloud.fileserver;

import android.content.Context;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TunnelManager {

    public interface TunnelListener {
        void onTunnelUrlReady(String url);
        void onTunnelError(String error);
        void onTunnelLog(String logLine);
        void onTunnelStopped(int exitCode, String lastLine);
    }

    private static final Pattern TRY_CLOUDFLARE_URL =
            Pattern.compile("https://(?!api\\.)[a-zA-Z0-9-]+\\.trycloudflare\\.com");
    private static final int MAX_LOG_LINES = 25;

    private final Context context;
    private final TunnelListener listener;
    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private final Deque<String> recentLines = new ArrayDeque<>();

    private volatile Process process;
    private volatile Thread readerThread;
    private volatile String currentUrl;

    public TunnelManager(Context context, TunnelListener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public synchronized void start(int localPort) {
        stop();
        stopping.set(false);
        currentUrl = null;
        synchronized (recentLines) {
            recentLines.clear();
        }

        File binary = new File(context.getApplicationInfo().nativeLibraryDir,
                AppConfig.CLOUDFLARED_LIB_NAME);
        if (!binary.exists()) {
            String msg = "libcloudflared.so missing in "
                    + context.getApplicationInfo().nativeLibraryDir
                    + " (ABI: " + Arrays.toString(Build.SUPPORTED_ABIS) + ")";
            recordLine(msg);
            listener.onTunnelError(msg);
            return;
        }
        if (!binary.canExecute()) {
            //noinspection ResultOfMethodCallIgnored
            binary.setExecutable(true, true);
        }

        recordLine("Binary OK (" + (binary.length() / 1024 / 1024) + " MB, exec=" + binary.canExecute() + ")");

        // Force HTTP/2 TCP transport + IPv4 edge for reliability on Android mobile networks
        // where UDP/7844 (QUIC) is commonly blocked by carriers and routers.
        List<String> command = Arrays.asList(
                binary.getAbsolutePath(),
                "tunnel",
                "--url",
                "http://" + AppConfig.BIND_HOST + ":" + localPort,
                "--no-autoupdate",
                "--protocol",
                "http2",
                "--edge-ip-version",
                "4"
        );

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            pb.directory(context.getFilesDir());

            Map<String, String> env = pb.environment();
            env.put("HOME", context.getFilesDir().getAbsolutePath());
            env.put("TMPDIR", context.getCacheDir().getAbsolutePath());
            env.put("XDG_CONFIG_HOME", context.getFilesDir().getAbsolutePath());
            env.put("GODEBUG", "netdns=go");

            // Point Go TLS verification to Android's system CA certificate store
            File apexCerts = new File("/apex/com.android.conscrypt/cacerts");
            File sysCerts = new File("/system/etc/security/cacerts");
            if (apexCerts.isDirectory()) {
                env.put("SSL_CERT_DIR", apexCerts.getAbsolutePath());
                recordLine("TLS certs: " + apexCerts.getAbsolutePath());
            } else if (sysCerts.isDirectory()) {
                env.put("SSL_CERT_DIR", sysCerts.getAbsolutePath());
                recordLine("TLS certs: " + sysCerts.getAbsolutePath());
            }

            recordLine("Launching cloudflared (http2/ipv4)...");
            Process started = pb.start();
            this.process = started;

            readerThread = new Thread(() -> readOutputLoop(started), "CloudflaredReader");
            readerThread.setDaemon(true);
            readerThread.start();
        } catch (IOException e) {
            String msg = "Failed to execute cloudflared: " + e.getMessage();
            recordLine(msg);
            listener.onTunnelError(msg);
        }
    }

    private void readOutputLoop(Process proc) {
        boolean urlReported = false;
        boolean selfCheckStarted = false;
        String lastMeaningfulLine = "";
        int exitCode = -1;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!stopping.get() && (line = reader.readLine()) != null) {
                String clean = line.replaceAll("\u001B\\[[;\\d]*m", "").trim();
                if (!clean.isEmpty()) {
                    lastMeaningfulLine = clean;
                    recordLine(clean);
                    listener.onTunnelLog(clean);
                }
                Matcher matcher = TRY_CLOUDFLARE_URL.matcher(clean);
                if (!urlReported && matcher.find()) {
                    String foundUrl = matcher.group(0);
                    currentUrl = foundUrl;
                    urlReported = true;
                    listener.onTunnelUrlReady(foundUrl);
                }
                if (urlReported && !selfCheckStarted && clean.contains("Registered tunnel connection")) {
                    selfCheckStarted = true;
                    String checkUrl = currentUrl;
                    Thread checker = new Thread(() -> runPublicReachabilityCheck(checkUrl), "TunnelCheck");
                    checker.setDaemon(true);
                    checker.start();
                }
            }
            if (!stopping.get()) {
                try {
                    exitCode = proc.waitFor();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        } catch (IOException e) {
            if (!stopping.get()) {
                String msg = "Tunnel stream closed: " + e.getMessage();
                recordLine(msg);
                listener.onTunnelError(msg);
            }
        } finally {
            currentUrl = null;
            if (!stopping.get()) {
                if (lastMeaningfulLine.isEmpty()) {
                    lastMeaningfulLine = "Process exited with code " + exitCode;
                }
                recordLine("cloudflared exited (code=" + exitCode + ")");
                listener.onTunnelStopped(exitCode, lastMeaningfulLine);
            }
        }
    }

    private void runPublicReachabilityCheck(String baseUrl) {
        if (baseUrl == null || baseUrl.isEmpty() || stopping.get()) return;
        for (int attempt = 1; attempt <= 3 && !stopping.get(); attempt++) {
            HttpURLConnection conn = null;
            try {
                Thread.sleep(attempt == 1 ? 4_000L : 5_000L);
                if (stopping.get()) return;
                conn = (HttpURLConnection) new URL(baseUrl + "/login").openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(10_000);
                conn.setInstanceFollowRedirects(false);
                int code = conn.getResponseCode();
                String msg = "Public URL check (" + baseUrl + "): HTTP " + code
                        + (code >= 200 && code < 400 ? " OK" : "");
                recordLine(msg);
                listener.onTunnelLog(msg);
                return;
            } catch (Exception e) {
                String err = "Public URL check #" + attempt + " failed: "
                        + e.getClass().getSimpleName() + ": " + e.getMessage();
                recordLine(err);
                listener.onTunnelLog(err);
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
    }

    private void recordLine(String line) {
        synchronized (recentLines) {
            if (recentLines.size() >= MAX_LOG_LINES) {
                recentLines.pollFirst();
            }
            recentLines.addLast(line);
        }
    }

    public String getRecentLogs() {
        StringBuilder sb = new StringBuilder();
        synchronized (recentLines) {
            for (String s : recentLines) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(s);
            }
        }
        return sb.toString();
    }

    public synchronized void stop() {
        stopping.set(true);
        currentUrl = null;

        Process proc = this.process;
        this.process = null;
        if (proc != null) {
            proc.destroy();
            try {
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                proc.destroyForcibly();
            }
        }

        Thread t = this.readerThread;
        this.readerThread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    public String getCurrentUrl() {
        return currentUrl;
    }

    public boolean isRunning() {
        Process proc = this.process;
        return proc != null && proc.isAlive();
    }
}
