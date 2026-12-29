package com.personalcloud.fileserver;

import android.content.Context;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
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
    private static final Pattern NGROK_URL =
            Pattern.compile("https://[a-zA-Z0-9.-]+\\.(?:ngrok-free\\.app|ngrok-free\\.dev|ngrok\\.app|ngrok\\.io)");
    private static final int MAX_LOG_LINES = 30;

    private final Context context;
    private final PrefsManager prefs;
    private final TunnelListener listener;
    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private final Deque<String> recentLines = new ArrayDeque<>();

    private volatile Process process;
    private volatile Thread readerThread;
    private volatile Thread ngrokApiThread;
    private volatile String currentUrl;
    private volatile String activeProvider = "None";

    public TunnelManager(Context context, TunnelListener listener) {
        this.context = context.getApplicationContext();
        this.prefs = new PrefsManager(this.context);
        this.listener = listener;
    }

    public String getActiveProvider() {
        return activeProvider;
    }

    public synchronized void start(int localPort) {
        stop();
        stopping.set(false);
        currentUrl = null;
        synchronized (recentLines) {
            recentLines.clear();
        }

        String ngrokToken = prefs.getNgrokAuthtoken();
        File ngrokBin = new File(context.getApplicationInfo().nativeLibraryDir, AppConfig.NGROK_LIB_NAME);

        if (AppConfig.isNgrokConfigured(ngrokToken) && ngrokBin.exists()) {
            startNgrok(ngrokBin, ngrokToken.trim(), prefs.getNgrokDomain(), localPort);
        } else {
            if (AppConfig.isNgrokConfigured(ngrokToken) && !ngrokBin.exists()) {
                recordLine("libngrok.so missing — falling back to Cloudflare Tunnel.");
            } else {
                recordLine("NGROK_AUTHTOKEN not set — using Cloudflare Tunnel.");
            }
            startCloudflared(localPort);
        }
    }

    private void startNgrok(File binary, String authtoken, String rawDomain, int localPort) {
        activeProvider = "Ngrok";
        if (!binary.canExecute()) {
            //noinspection ResultOfMethodCallIgnored
            binary.setExecutable(true, true);
        }
        recordLine("Starting Ngrok (" + (binary.length() / 1024 / 1024) + " MB, exec=" + binary.canExecute() + ")");

        File configFile = new File(context.getFilesDir(), "ngrok.yml");
        try {
            // Use YAML v2 schema supported across all ngrok v3 releases
            String yaml = "version: \"2\"\n"
                    + "authtoken: " + quoteYaml(authtoken) + "\n"
                    + "web_addr: 127.0.0.1:4040\n";
            try (FileOutputStream fos = new FileOutputStream(configFile)) {
                fos.write(yaml.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            //noinspection ResultOfMethodCallIgnored
            configFile.setReadable(false, false);
            //noinspection ResultOfMethodCallIgnored
            configFile.setReadable(true, true);
            //noinspection ResultOfMethodCallIgnored
            configFile.setWritable(false, false);
            //noinspection ResultOfMethodCallIgnored
            configFile.setWritable(true, true);
        } catch (IOException e) {
            String msg = "Failed to write ngrok config: " + e.getMessage();
            recordLine(msg);
            listener.onTunnelError(msg);
            return;
        }

        List<String> command = new ArrayList<>();
        command.add(binary.getAbsolutePath());
        command.add("http");
        command.add("http://" + AppConfig.BIND_HOST + ":" + localPort);
        command.add("--config");
        command.add(configFile.getAbsolutePath());
        command.add("--log");
        command.add("stdout");

        String cleanedDomain = normalizeNgrokDomain(rawDomain);
        if (!cleanedDomain.isEmpty()) {
            command.add("--url=https://" + cleanedDomain);
            recordLine("Ngrok static domain: " + cleanedDomain);
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            pb.directory(context.getFilesDir());
            applyAndroidGoEnv(pb.environment());

            Process started = pb.start();
            this.process = started;

            AtomicBoolean urlReported = new AtomicBoolean(false);
            readerThread = new Thread(
                    () -> readOutputLoop(started, NGROK_URL, urlReported, authtoken, false),
                    "NgrokReader");
            readerThread.setDaemon(true);
            readerThread.start();

            ngrokApiThread = new Thread(
                    () -> pollNgrokLocalApi(urlReported),
                    "NgrokApiPoller");
            ngrokApiThread.setDaemon(true);
            ngrokApiThread.start();
        } catch (IOException e) {
            String msg = "Failed to execute ngrok: " + e.getMessage();
            recordLine(msg);
            listener.onTunnelError(msg);
        }
    }

    private void pollNgrokLocalApi(AtomicBoolean urlReported) {
        for (int i = 0; i < 30 && !stopping.get() && !urlReported.get(); i++) {
            HttpURLConnection conn = null;
            try {
                Thread.sleep(1_000L);
                if (stopping.get() || urlReported.get()) return;

                conn = (HttpURLConnection) new URL("http://127.0.0.1:4040/api/tunnels").openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(2_000);
                conn.setReadTimeout(2_000);
                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) continue;

                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }
                JSONObject json = new JSONObject(sb.toString());
                JSONArray tunnels = json.optJSONArray("tunnels");
                if (tunnels == null) continue;
                for (int t = 0; t < tunnels.length(); t++) {
                    JSONObject obj = tunnels.optJSONObject(t);
                    if (obj == null) continue;
                    String pubUrl = obj.optString("public_url", "").trim();
                    if (pubUrl.startsWith("https://")) {
                        if (urlReported.compareAndSet(false, true)) {
                            currentUrl = pubUrl;
                            recordLine("Ngrok URL ready: " + pubUrl);
                            listener.onTunnelLog("Ngrok URL ready: " + pubUrl);
                            listener.onTunnelUrlReady(pubUrl);
                            startReachabilityCheck(pubUrl);
                        }
                        return;
                    }
                }
            } catch (Exception ignored) {
                // Retry until ngrok API comes up
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    private void startCloudflared(int localPort) {
        activeProvider = "Cloudflare";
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
            applyAndroidGoEnv(pb.environment());

            recordLine("Launching cloudflared (http2/ipv4)...");
            Process started = pb.start();
            this.process = started;

            AtomicBoolean urlReported = new AtomicBoolean(false);
            readerThread = new Thread(
                    () -> readOutputLoop(started, TRY_CLOUDFLARE_URL, urlReported, null, true),
                    "CloudflaredReader");
            readerThread.setDaemon(true);
            readerThread.start();
        } catch (IOException e) {
            String msg = "Failed to execute cloudflared: " + e.getMessage();
            recordLine(msg);
            listener.onTunnelError(msg);
        }
    }

    private void applyAndroidGoEnv(Map<String, String> env) {
        env.put("HOME", context.getFilesDir().getAbsolutePath());
        env.put("TMPDIR", context.getCacheDir().getAbsolutePath());
        env.put("XDG_CONFIG_HOME", context.getFilesDir().getAbsolutePath());
        env.put("GODEBUG", "netdns=go");

        File apexCerts = new File("/apex/com.android.conscrypt/cacerts");
        File sysCerts = new File("/system/etc/security/cacerts");
        if (apexCerts.isDirectory()) {
            env.put("SSL_CERT_DIR", apexCerts.getAbsolutePath());
            recordLine("TLS certs: " + apexCerts.getAbsolutePath());
        } else if (sysCerts.isDirectory()) {
            env.put("SSL_CERT_DIR", sysCerts.getAbsolutePath());
            recordLine("TLS certs: " + sysCerts.getAbsolutePath());
        }
    }

    private void readOutputLoop(
            Process proc,
            Pattern urlPattern,
            AtomicBoolean urlReported,
            String secretToRedact,
            boolean waitForCloudflareRegister) {
        boolean selfCheckStarted = false;
        String lastMeaningfulLine = "";
        int exitCode = -1;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!stopping.get() && (line = reader.readLine()) != null) {
                String clean = line.replaceAll("\u001B\\[[;\\d]*m", "").trim();
                if (secretToRedact != null && !secretToRedact.isEmpty()) {
                    clean = clean.replace(secretToRedact, "[REDACTED]");
                }
                if (!clean.isEmpty()) {
                    lastMeaningfulLine = clean;
                    recordLine(clean);
                    listener.onTunnelLog(clean);
                }
                Matcher matcher = urlPattern.matcher(clean);
                if (!urlReported.get() && matcher.find()) {
                    String foundUrl = matcher.group(0);
                    if (urlReported.compareAndSet(false, true)) {
                        currentUrl = foundUrl;
                        listener.onTunnelUrlReady(foundUrl);
                        if (!waitForCloudflareRegister && !selfCheckStarted) {
                            selfCheckStarted = true;
                            startReachabilityCheck(foundUrl);
                        }
                    }
                }
                if (waitForCloudflareRegister && urlReported.get() && !selfCheckStarted
                        && clean.contains("Registered tunnel connection")) {
                    selfCheckStarted = true;
                    startReachabilityCheck(currentUrl);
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
                recordLine(activeProvider + " exited (code=" + exitCode + ")");
                listener.onTunnelStopped(exitCode, lastMeaningfulLine);
            }
        }
    }

    private void startReachabilityCheck(String baseUrl) {
        Thread checker = new Thread(() -> runPublicReachabilityCheck(baseUrl), "TunnelCheck");
        checker.setDaemon(true);
        checker.start();
    }

    private void runPublicReachabilityCheck(String baseUrl) {
        if (baseUrl == null || baseUrl.isEmpty() || stopping.get()) return;
        for (int attempt = 1; attempt <= 3 && !stopping.get(); attempt++) {
            HttpURLConnection conn = null;
            try {
                Thread.sleep(attempt == 1 ? 3_500L : 4_500L);
                if (stopping.get()) return;
                conn = (HttpURLConnection) new URL(baseUrl + "/login").openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(10_000);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("ngrok-skip-browser-warning", "true");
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

    private static String normalizeNgrokDomain(String raw) {
        if (raw == null) return "";
        String d = raw.trim().toLowerCase(Locale.ROOT);
        d = d.replaceFirst("^https?://", "");
        int slash = d.indexOf('/');
        if (slash >= 0) d = d.substring(0, slash);
        return d;
    }

    private static String quoteYaml(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private void recordLine(String line) {
        synchronized (recentLines) {
            if (recentLines.size() >= MAX_LOG_LINES) {
                recentLines.pollFirst();
            }
            recentLines.addLast(line);
        }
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
        if (t != null) t.interrupt();

        Thread api = this.ngrokApiThread;
        this.ngrokApiThread = null;
        if (api != null) api.interrupt();
    }

    public String getCurrentUrl() {
        return currentUrl;
    }

    public boolean isRunning() {
        Process proc = this.process;
        return proc != null && proc.isAlive();
    }
}
