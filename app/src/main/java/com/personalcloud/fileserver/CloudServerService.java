package com.personalcloud.fileserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CloudServerService extends Service
        implements TunnelManager.TunnelListener, TelegramBotService.CommandListener {

    public enum ServerState {
        OFFLINE,
        STARTING,
        ONLINE
    }

    private static final int MAX_DIAG_LINES = 30;
    private static volatile ServerState currentState = ServerState.OFFLINE;
    private static volatile String currentTunnelUrl = null;
    private static volatile String lastStatusMessage = "Ready to launch on localhost:" + AppConfig.SERVER_PORT;
    private static volatile long startTimeMs = 0L;
    private static final Deque<String> diagnosticsLog = new ArrayDeque<>();

    private final ExecutorService controlExecutor = Executors.newSingleThreadExecutor();

    private FileServer fileServer;
    private TunnelManager tunnelManager;
    private TelegramBotService telegramBot;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static ServerState getCurrentState() {
        return currentState;
    }

    public static String getCurrentTunnelUrl() {
        return currentTunnelUrl;
    }

    public static String getLastStatusMessage() {
        return lastStatusMessage;
    }

    public static String getDiagnosticsText() {
        StringBuilder sb = new StringBuilder();
        synchronized (diagnosticsLog) {
            for (String line : diagnosticsLog) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        return sb.length() == 0 ? "No logs yet. Tap Start Server to view tunnel & Telegram output." : sb.toString();
    }

    private static void appendDiag(String line) {
        if (line == null || line.trim().isEmpty()) return;
        synchronized (diagnosticsLog) {
            if (diagnosticsLog.size() >= MAX_DIAG_LINES) {
                diagnosticsLog.pollFirst();
            }
            diagnosticsLog.addLast(line.trim());
        }
    }

    private static void clearDiag() {
        synchronized (diagnosticsLog) {
            diagnosticsLog.clear();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        tunnelManager = new TunnelManager(this, this);
        telegramBot = new TelegramBotService(this, this);
        acquireLocks();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : AppConfig.ACTION_START;
        if (action == null) {
            action = AppConfig.ACTION_START;
        }

        if (AppConfig.ACTION_STOP.equals(action)) {
            promoteToForeground("Stopping server…");
            controlExecutor.execute(() -> {
                stopAllComponents();
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            });
            return START_NOT_STICKY;
        }

        if (AppConfig.ACTION_RESTART.equals(action)) {
            promoteToForeground("Restarting server…");
            controlExecutor.execute(this::restartServerAndTunnel);
            return START_STICKY;
        }

        promoteToForeground("Starting file server…");
        controlExecutor.execute(this::startServerAndTunnel);
        return START_STICKY;
    }

    private void startServerAndTunnel() {
        if (currentState == ServerState.ONLINE && fileServer != null && tunnelManager.isRunning()) {
            broadcastState(currentState, currentTunnelUrl, lastStatusMessage);
            return;
        }

        clearDiag();
        appendDiag("Starting local HTTP server on " + AppConfig.BIND_HOST + ":" + AppConfig.SERVER_PORT);
        updateState(ServerState.STARTING, null, "Starting HTTP server & public tunnel…");
        stopComponentsQuietly();

        try {
            fileServer = new FileServer(this, AppConfig.BIND_HOST, AppConfig.SERVER_PORT);
            fileServer.start(30_000, false);
            startTimeMs = System.currentTimeMillis();
            appendDiag("Local HTTP server running.");
        } catch (IOException e) {
            appendDiag("HTTP bind failed: " + e.getMessage());
            updateState(ServerState.OFFLINE, null,
                    "Failed to bind port " + AppConfig.SERVER_PORT + ": " + e.getMessage());
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }

        telegramBot.startPolling();
        telegramBot.sendServerStartedAlert();
        tunnelManager.start(AppConfig.SERVER_PORT);
    }

    private void restartServerAndTunnel() {
        updateState(ServerState.STARTING, null, "Restarting server & generating new tunnel URL…");
        stopComponentsQuietly();
        if (telegramBot != null) {
            telegramBot.stopPolling();
        }
        startServerAndTunnel();
    }

    private void stopComponentsQuietly() {
        if (tunnelManager != null) {
            tunnelManager.stop();
        }
        if (fileServer != null) {
            fileServer.stop();
            fileServer = null;
        }
    }

    private void stopAllComponents() {
        if (telegramBot != null) {
            telegramBot.stopPolling();
        }
        stopComponentsQuietly();
        startTimeMs = 0L;
        appendDiag("Server stopped.");
        updateState(ServerState.OFFLINE, null, "Server stopped");
    }

    @Override
    public void onTunnelUrlReady(String url) {
        if (fileServer != null) {
            fileServer.setPublicTunnelUrl(url);
        }
        appendDiag("Tunnel ready: " + url);
        updateState(ServerState.ONLINE, url, "Serving /storage/emulated/0 securely");
        telegramBot.sendTunnelAlert(url);
    }

    @Override
    public void onTunnelError(String error) {
        if (fileServer != null) {
            fileServer.setPublicTunnelUrl("");
        }
        appendDiag("Tunnel error: " + error);
        if (fileServer != null && fileServer.isAlive()) {
            updateState(ServerState.STARTING, null, "Tunnel error: " + error);
        } else {
            updateState(ServerState.OFFLINE, null, error);
        }
        telegramBot.sendTunnelErrorAlert(error);
    }

    @Override
    public void onTunnelLog(String logLine) {
        appendDiag(logLine);
        broadcastState(currentState, currentTunnelUrl, lastStatusMessage);
    }

    @Override
    public void onTunnelStopped(int exitCode, String lastLine) {
        if (fileServer != null) {
            fileServer.setPublicTunnelUrl("");
        }
        String detail = "Tunnel stopped (code " + exitCode + "): " + lastLine;
        appendDiag(detail);
        if (fileServer != null && fileServer.isAlive()) {
            updateState(ServerState.STARTING, null, detail);
        }
        telegramBot.sendTunnelErrorAlert(detail);
    }

    @Override
    public String getActiveTunnelUrl() {
        return currentTunnelUrl;
    }

    @Override
    public boolean isTunnelAlive() {
        return tunnelManager != null && tunnelManager.isRunning();
    }

    @Override
    public long getServerUptimeMs() {
        return startTimeMs > 0 ? (System.currentTimeMillis() - startTimeMs) : 0L;
    }

    @Override
    public void onRequestRestartTunnel() {
        controlExecutor.execute(() -> {
            if (fileServer == null || !fileServer.isAlive()) {
                restartServerAndTunnel();
            } else {
                appendDiag("Restarting Cloudflare tunnel...");
                updateState(ServerState.STARTING, null, "Generating fresh tunnel link…");
                tunnelManager.start(AppConfig.SERVER_PORT);
            }
        });
    }

    @Override
    public void onRequestFullRestart() {
        controlExecutor.execute(this::restartServerAndTunnel);
    }

    @Override
    public void onTelegramStatus(String statusMessage) {
        appendDiag(statusMessage);
        broadcastState(currentState, currentTunnelUrl, lastStatusMessage);
    }

    private void updateState(ServerState state, String url, String message) {
        currentState = state;
        currentTunnelUrl = url;
        lastStatusMessage = message;
        updateNotification(url != null ? url : message);
        broadcastState(state, url, message);
    }

    private void broadcastState(ServerState state, String url, String message) {
        Intent intent = new Intent(AppConfig.ACTION_STATE_CHANGED);
        intent.setPackage(getPackageName());
        intent.putExtra(AppConfig.EXTRA_STATE, state.name());
        intent.putExtra(AppConfig.EXTRA_URL, url == null ? "" : url);
        intent.putExtra(AppConfig.EXTRA_MESSAGE, message == null ? "" : message);
        intent.putExtra(AppConfig.EXTRA_DIAGNOSTICS, getDiagnosticsText());
        sendBroadcast(intent);
    }

    private void promoteToForeground(String text) {
        Notification notification = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(AppConfig.NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(AppConfig.NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(AppConfig.NOTIFICATION_ID, buildNotification(text));
        }
    }

    private Notification buildNotification(String contentText) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPending = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, CloudServerService.class);
        stopIntent.setAction(AppConfig.ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent restartIntent = new Intent(this, CloudServerService.class);
        restartIntent.setAction(AppConfig.ACTION_RESTART);
        PendingIntent restartPending = PendingIntent.getService(
                this, 2, restartIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, AppConfig.NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.app_name) + " · " + currentState.name())
                .setContentText(contentText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPending)
                .addAction(0, "Restart", restartPending)
                .addAction(0, "Stop", stopPending)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    AppConfig.NOTIFICATION_CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.notif_channel_desc));
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCloud::ServerWakeLock");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null && wifiLock == null) {
            int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wm.createWifiLock(mode, "PocketCloud::WifiLock");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        wakeLock = null;
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
        wifiLock = null;
    }

    @Override
    public void onDestroy() {
        if (telegramBot != null) {
            telegramBot.shutdown();
        }
        stopComponentsQuietly();
        controlExecutor.shutdownNow();
        releaseLocks();
        currentState = ServerState.OFFLINE;
        currentTunnelUrl = null;
        startTimeMs = 0L;
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
