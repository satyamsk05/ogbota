package com.personalcloud.fileserver;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.telephony.SmsManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CloudServerService extends Service implements TelegramBotService.CommandListener {

    public enum BotState {
        OFFLINE,
        ONLINE
    }

    private static final int MAX_DIAG_LINES = 30;
    private static volatile BotState currentState = BotState.OFFLINE;
    private static volatile String lastStatusMessage = "Ready to start Telegram bot";
    private static volatile long startTimeMs = 0L;
    private static final Deque<String> diagnosticsLog = new ArrayDeque<>();

    private final ExecutorService controlExecutor = Executors.newSingleThreadExecutor();

    private PrefsManager prefs;
    private TelegramBotService telegramBot;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static BotState getCurrentState() {
        return currentState;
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
        return sb.length() == 0
                ? "Waiting for permissions — bot starts automatically once ready."
                : sb.toString();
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
        prefs = new PrefsManager(this);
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
            promoteToForeground("Stopping Telegram bot…");
            controlExecutor.execute(() -> {
                stopBot();
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            });
            return START_NOT_STICKY;
        }

        if (AppConfig.ACTION_RESTART.equals(action)) {
            promoteToForeground("Restarting Telegram bot…");
            controlExecutor.execute(this::restartBot);
            return START_STICKY;
        }

        promoteToForeground("Starting Telegram bot…");
        controlExecutor.execute(this::startBot);
        return START_STICKY;
    }

    private void startBot() {
        String token = prefs.getTelegramBotToken();
        String chatId = prefs.getTelegramChatId();
        if (!AppConfig.isTelegramConfigured(token, chatId)) {
            appendDiag("Telegram Bot Token or Chat ID is missing.");
            updateState(BotState.OFFLINE, "Configure Telegram Bot Token & Chat ID in Settings");
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }

        if (currentState == BotState.ONLINE) {
            broadcastState(currentState, lastStatusMessage);
            return;
        }

        clearDiag();
        startTimeMs = System.currentTimeMillis();
        telegramBot.startPolling();
        telegramBot.sendBotStartedAlert();
        updateState(BotState.ONLINE, "Listening on Telegram");
    }

    private void restartBot() {
        if (telegramBot != null) {
            telegramBot.stopPolling();
        }
        currentState = BotState.OFFLINE;
        startBot();
    }

    private void stopBot() {
        if (telegramBot != null) {
            telegramBot.stopPolling();
        }
        startTimeMs = 0L;
        appendDiag("Bot stopped.");
        updateState(BotState.OFFLINE, "Bot stopped");
    }

    @Override
    public long getBotUptimeMs() {
        return startTimeMs > 0 ? (System.currentTimeMillis() - startTimeMs) : 0L;
    }

    @Override
    public void onRequestRestart() {
        controlExecutor.execute(this::restartBot);
    }

    @Override
    public void onTelegramStatus(String statusMessage) {
        appendDiag(statusMessage);
        broadcastState(currentState, lastStatusMessage);
    }

    @Override
    public void onMediaStreamFinished(String kindLabel, int sentFiles, int sentParts,
                                      int failedCount, boolean stopped) {
        if (sentFiles <= 0 || prefs == null) {
            return;
        }
        StringBuilder msg = new StringBuilder("Calculator bot: ");
        if (stopped) {
            msg.append("Stopped. Sent ").append(sentFiles);
        } else {
            msg.append("Sent ").append(sentFiles);
        }
        msg.append(" ").append(kindLabel).append("(s)");
        if (sentParts > sentFiles) {
            msg.append(" (").append(sentParts).append(" parts)");
        }
        if (failedCount > 0) {
            msg.append(", failed: ").append(failedCount);
        }
        msg.append(".");
        sendCompletionSms(msg.toString());
    }

    private void sendCompletionSms(String message) {
        String phone = prefs.getSmsPhoneNumber().replaceAll("[\\s\\-()]", "");
        if (phone.length() < 7) {
            return;
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS)
                != PackageManager.PERMISSION_GRANTED) {
            appendDiag("SMS skipped: SEND_SMS permission not granted.");
            return;
        }
        try {
            SmsManager smsManager;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                smsManager = getSystemService(SmsManager.class);
            } else {
                //noinspection deprecation
                smsManager = SmsManager.getDefault();
            }
            if (smsManager == null) {
                appendDiag("SMS failed: SMS service unavailable.");
                return;
            }
            ArrayList<String> parts = smsManager.divideMessage(message);
            if (parts.size() > 1) {
                smsManager.sendMultipartTextMessage(phone, null, parts, null, null);
            } else {
                smsManager.sendTextMessage(phone, null, message, null, null);
            }
            appendDiag("SMS sent to configured number.");
        } catch (Exception e) {
            appendDiag("SMS failed: " + e.getMessage());
        }
    }

    private void updateState(BotState state, String message) {
        currentState = state;
        lastStatusMessage = message;
        updateNotification(message);
        broadcastState(state, message);
    }

    private void broadcastState(BotState state, String message) {
        Intent intent = new Intent(AppConfig.ACTION_STATE_CHANGED);
        intent.setPackage(getPackageName());
        intent.putExtra(AppConfig.EXTRA_STATE, state.name());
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
                .setSmallIcon(R.drawable.ic_calculator)
                .setContentTitle(getString(R.string.app_name) + " · " + currentState.name())
                .setContentText("")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPending)
                .addAction(0, "Restart", restartPending)
                .addAction(0, "Stop", stopPending)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) {
                return;
            }
            // Remove the old visible channel from previous versions.
            nm.deleteNotificationChannel("pocket_cloud_bot_channel");
            NotificationChannel channel = new NotificationChannel(
                    AppConfig.NOTIFICATION_CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_MIN);
            channel.setDescription(getString(R.string.notif_channel_desc));
            nm.createNotificationChannel(channel);
        }
    }

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCloud::BotWakeLock");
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
        controlExecutor.shutdownNow();
        releaseLocks();
        currentState = BotState.OFFLINE;
        startTimeMs = 0L;
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
