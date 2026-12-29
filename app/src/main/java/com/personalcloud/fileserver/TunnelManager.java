package com.personalcloud.fileserver;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TunnelManager {

    public interface TunnelListener {
        void onTunnelUrlReady(String url);
        void onTunnelError(String error);
        void onTunnelStopped();
    }

    private static final Pattern TRY_CLOUDFLARE_URL =
            Pattern.compile("https://(?!api\\.)[a-zA-Z0-9-]+\\.trycloudflare\\.com");

    private final Context context;
    private final TunnelListener listener;
    private final AtomicBoolean stopping = new AtomicBoolean(false);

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

        File binary = new File(context.getApplicationInfo().nativeLibraryDir,
                AppConfig.CLOUDFLARED_LIB_NAME);
        if (!binary.exists()) {
            listener.onTunnelError("cloudflared binary missing in nativeLibraryDir");
            return;
        }
        if (!binary.canExecute()) {
            //noinspection ResultOfMethodCallIgnored
            binary.setExecutable(true, true);
        }

        List<String> command = Arrays.asList(
                binary.getAbsolutePath(),
                "tunnel",
                "--url",
                "http://" + AppConfig.BIND_HOST + ":" + localPort,
                "--no-autoupdate"
        );

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            pb.directory(context.getFilesDir());
            pb.environment().put("HOME", context.getFilesDir().getAbsolutePath());

            Process started = pb.start();
            this.process = started;

            readerThread = new Thread(() -> readOutputLoop(started), "CloudflaredReader");
            readerThread.setDaemon(true);
            readerThread.start();
        } catch (IOException e) {
            listener.onTunnelError("Failed to start cloudflared: " + e.getMessage());
        }
    }

    private void readOutputLoop(Process proc) {
        boolean urlReported = false;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!stopping.get() && (line = reader.readLine()) != null) {
                Matcher matcher = TRY_CLOUDFLARE_URL.matcher(line);
                if (!urlReported && matcher.find()) {
                    String foundUrl = matcher.group(0);
                    currentUrl = foundUrl;
                    urlReported = true;
                    listener.onTunnelUrlReady(foundUrl);
                }
            }
        } catch (IOException e) {
            if (!stopping.get()) {
                listener.onTunnelError("Tunnel stream closed: " + e.getMessage());
            }
        } finally {
            currentUrl = null;
            if (!stopping.get()) {
                listener.onTunnelStopped();
            }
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
