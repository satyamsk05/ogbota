package com.personalcloud.fileserver;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class TelegramBotService {

    public interface CommandListener {
        String getActiveTunnelUrl();
        boolean isTunnelAlive();
        long getServerUptimeMs();
        void onRequestRestartTunnel();
        void onRequestFullRestart();
        void onTelegramStatus(String statusMessage);
    }

    public interface SendCallback {
        void onResult(boolean ok, String detail);
    }

    private final Context context;
    private final PrefsManager prefs;
    private final CommandListener listener;
    private final ExecutorService sendExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile Thread pollThread;
    private volatile HttpURLConnection activePollConn;
    private volatile long lastUpdateId = 0;

    public TelegramBotService(Context context, CommandListener listener) {
        this.context = context.getApplicationContext();
        this.prefs = new PrefsManager(context);
        this.listener = listener;
    }

    public void startPolling() {
        String token = prefs.getTelegramBotToken();
        String chatId = prefs.getTelegramChatId();
        if (!AppConfig.isTelegramConfigured(token, chatId)) {
            reportStatus("Telegram not configured (need valid bot token & numeric chat ID).");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }

        reportStatus("Telegram polling started for chat " + chatId);
        pollThread = new Thread(this::pollLoop, "TelegramBotPolling");
        pollThread.setDaemon(true);
        pollThread.start();
    }

    public void stopPolling() {
        running.set(false);
        HttpURLConnection conn = activePollConn;
        activePollConn = null;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {}
        }
        Thread t = pollThread;
        pollThread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    public void shutdown() {
        stopPolling();
        sendExecutor.shutdownNow();
    }

    public void sendServerStartedAlert() {
        String token = prefs.getTelegramBotToken();
        String chatId = prefs.getTelegramChatId();
        if (!AppConfig.isTelegramConfigured(token, chatId)) {
            return;
        }
        String html = "<b>PocketCloud Started</b>\n"
                + "Local file server is running. Creating public Cloudflare tunnel link…";
        sendMessageAsync(token, chatId, html, null);
    }

    public void sendTunnelAlert(String tunnelUrl) {
        String token = prefs.getTelegramBotToken();
        String chatId = prefs.getTelegramChatId();
        if (!AppConfig.isTelegramConfigured(token, chatId) || tunnelUrl == null) {
            return;
        }
        String safeUrl = escapeHtml(tunnelUrl);
        String html = "<b>PocketCloud is Online</b>\n\n"
                + "Your secure file server is ready:\n"
                + "<a href=\"" + safeUrl + "\">Open PocketCloud</a>\n\n"
                + "Direct URL: <code>" + safeUrl + "</code>\n\n"
                + "Commands: <code>/link</code> <code>/status</code> <code>/restart</code>";
        sendMessageAsync(token, chatId, html, null);
    }

    public void sendTunnelErrorAlert(String errorDetail) {
        String token = prefs.getTelegramBotToken();
        String chatId = prefs.getTelegramChatId();
        if (!AppConfig.isTelegramConfigured(token, chatId)) {
            return;
        }
        String html = "<b>PocketCloud Tunnel Error</b>\n"
                + "Could not generate public URL:\n<code>"
                + escapeHtml(truncate(errorDetail, 300)) + "</code>";
        sendMessageAsync(token, chatId, html, null);
    }

    public static void sendTestMessage(String token, String chatId, SendCallback callback) {
        if (!AppConfig.isTelegramConfigured(token, chatId)) {
            callback.onResult(false, "Enter a valid Bot Token and numeric Chat ID first.");
            return;
        }
        new Thread(() -> {
            String[] result = postSendMessage(
                    token.trim(),
                    chatId.trim(),
                    "<b>PocketCloud Connected!</b>\nYour Telegram bot alerts and remote commands are working.");
            callback.onResult("OK".equals(result[0]), result[1]);
        }, "TelegramTest").start();
    }

    private void pollLoop() {
        int consecutiveFailures = 0;
        while (running.get()) {
            String token = prefs.getTelegramBotToken();
            String configuredChatId = prefs.getTelegramChatId();
            if (!AppConfig.isTelegramConfigured(token, configuredChatId)) {
                sleepQuietly(10_000L);
                continue;
            }

            HttpURLConnection conn = null;
            try {
                String apiUrl = "https://api.telegram.org/bot" + token
                        + "/getUpdates?timeout=30&offset=" + (lastUpdateId + 1);
                conn = (HttpURLConnection) new URL(apiUrl).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(40_000);
                activePollConn = conn;

                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    String err = readErrorDescription(conn, code);
                    reportStatus("Telegram poll error: " + err);
                    consecutiveFailures++;
                    sleepQuietly(Math.min(20_000L, 4_000L * consecutiveFailures));
                    continue;
                }

                String body = readStream(conn.getInputStream());
                JSONObject json = new JSONObject(body);
                if (!json.optBoolean("ok", false)) {
                    reportStatus("Telegram poll returned ok=false");
                    sleepQuietly(5_000L);
                    continue;
                }

                consecutiveFailures = 0;
                JSONArray results = json.optJSONArray("result");
                if (results != null) {
                    for (int i = 0; i < results.length(); i++) {
                        JSONObject update = results.optJSONObject(i);
                        if (update == null) continue;
                        long updateId = update.optLong("update_id", 0);
                        if (updateId >= lastUpdateId) {
                            lastUpdateId = updateId;
                        }
                        handleUpdate(update, token, configuredChatId);
                    }
                }
            } catch (Exception e) {
                if (running.get()) {
                    reportStatus("Telegram network error: " + sanitizeError(e.getMessage(), token));
                    consecutiveFailures++;
                    sleepQuietly(Math.min(20_000L, 4_000L * consecutiveFailures));
                }
            } finally {
                activePollConn = null;
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
    }

    private void handleUpdate(JSONObject update, String token, String configuredChatId) {
        JSONObject message = update.optJSONObject("message");
        if (message == null) return;
        JSONObject chat = message.optJSONObject("chat");
        if (chat == null) return;

        // Authorization check: only accept commands from the configured owner Chat ID
        String incomingChatId = String.valueOf(chat.optLong("id", 0));
        if (!configuredChatId.equals(incomingChatId)) {
            reportStatus("Ignored Telegram command from unauthorized chat " + incomingChatId);
            return;
        }

        String text = message.optString("text", "").trim();
        if (text.isEmpty()) return;

        String command = text.split("\\s+")[0];
        int atIdx = command.indexOf('@');
        if (atIdx >= 0) {
            command = command.substring(0, atIdx);
        }

        switch (command.toLowerCase(Locale.ROOT)) {
            case "/link":
                handleLinkCommand(token, configuredChatId);
                break;
            case "/status":
                handleStatusCommand(token, configuredChatId);
                break;
            case "/restart":
                sendMessageAsync(token, configuredChatId,
                        "Restarting the file server and generating a fresh tunnel link…", null);
                listener.onRequestFullRestart();
                break;
            case "/start":
            case "/help":
                sendMessageAsync(token, configuredChatId,
                        "<b>PocketCloud Commands</b>\n"
                                + "<code>/link</code> – Active public URL\n"
                                + "<code>/status</code> – Battery, storage &amp; uptime\n"
                                + "<code>/restart</code> – Restart server &amp; new link", null);
                break;
            default:
                break;
        }
    }

    private void handleLinkCommand(String token, String chatId) {
        String url = listener.getActiveTunnelUrl();
        if (url != null && listener.isTunnelAlive()) {
            String safeUrl = escapeHtml(url);
            sendMessageAsync(token, chatId,
                    "<b>Active PocketCloud Link</b>\n"
                            + "<a href=\"" + safeUrl + "\">Open PocketCloud</a>\n<code>"
                            + safeUrl + "</code>", null);
        } else {
            sendMessageAsync(token, chatId,
                    "Tunnel is currently offline. Restarting it now — I will send the new link as soon as it is ready.",
                    null);
            listener.onRequestRestartTunnel();
        }
    }

    private void handleStatusCommand(String token, String chatId) {
        String battery = readBatteryStatus();
        String storage = readStorageStatus();
        String uptime = formatDuration(listener.getServerUptimeMs());
        String tunnelUrl = listener.getActiveTunnelUrl();
        String tunnelState = (tunnelUrl != null && listener.isTunnelAlive())
                ? "<code>" + escapeHtml(tunnelUrl) + "</code>"
                : "Offline";

        String msg = "<b>PocketCloud Status</b>\n"
                + "• Battery: " + escapeHtml(battery) + "\n"
                + "• Storage Free: " + escapeHtml(storage) + "\n"
                + "• Uptime: " + escapeHtml(uptime) + "\n"
                + "• Tunnel: " + tunnelState;
        sendMessageAsync(token, chatId, msg, null);
    }

    private void sendMessageAsync(String token, String chatId, String htmlText, SendCallback callback) {
        sendExecutor.execute(() -> {
            String[] result = postSendMessage(token, chatId, htmlText);
            boolean ok = "OK".equals(result[0]);
            if (ok) {
                reportStatus("Telegram message sent.");
            } else {
                reportStatus("Telegram send failed: " + result[1]);
            }
            if (callback != null) {
                callback.onResult(ok, result[1]);
            }
        });
    }

    private static String[] postSendMessage(String token, String chatId, String htmlText) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://api.telegram.org/bot" + token + "/sendMessage");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(15_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

            JSONObject payload = new JSONObject();
            payload.put("chat_id", chatId);
            payload.put("text", htmlText);
            payload.put("parse_mode", "HTML");
            payload.put("disable_web_page_preview", true);

            byte[] data = payload.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(data);
                os.flush();
            }

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) {
                return new String[]{"OK", "Message delivered to Telegram!"};
            }
            return new String[]{"ERR", readErrorDescription(conn, code)};
        } catch (Exception e) {
            return new String[]{"ERR", sanitizeError(e.getMessage(), token)};
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String readErrorDescription(HttpURLConnection conn, int code) {
        try {
            InputStream errStream = conn.getErrorStream();
            if (errStream != null) {
                String body = readStream(errStream);
                JSONObject json = new JSONObject(body);
                String desc = json.optString("description", "");
                if (!desc.isEmpty()) {
                    return "HTTP " + code + ": " + desc;
                }
            }
        } catch (Exception ignored) {}
        return "HTTP " + code;
    }

    private void reportStatus(String status) {
        if (listener != null) {
            listener.onTelegramStatus(status);
        }
    }

    private String readBatteryStatus() {
        Intent status = context.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (status == null) return "Unknown";
        int level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        int chargingStatus = status.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        boolean charging = chargingStatus == BatteryManager.BATTERY_STATUS_CHARGING
                || chargingStatus == BatteryManager.BATTERY_STATUS_FULL;
        if (level < 0 || scale <= 0) return "Unknown";
        int pct = Math.round((level * 100f) / scale);
        return pct + "%" + (charging ? " (Charging)" : "");
    }

    private String readStorageStatus() {
        try {
            StatFs statFs = new StatFs(AppConfig.ROOT_STORAGE_PATH);
            long freeBytes = statFs.getAvailableBytes();
            long totalBytes = statFs.getTotalBytes();
            return formatBytes(freeBytes) + " / " + formatBytes(totalBytes);
        } catch (Exception e) {
            return "Unavailable";
        }
    }

    private static String formatBytes(long bytes) {
        double gb = bytes / (1024.0 * 1024.0 * 1024.0);
        if (gb >= 1.0) {
            return String.format(Locale.US, "%.1f GB", gb);
        }
        double mb = bytes / (1024.0 * 1024.0);
        return String.format(Locale.US, "%.0f MB", mb);
    }

    private static String formatDuration(long ms) {
        if (ms <= 0) return "0m 0s";
        long totalSec = ms / 1000L;
        long days = totalSec / 86_400L;
        long hours = (totalSec % 86_400L) / 3_600L;
        long mins = (totalSec % 3_600L) / 60L;
        long secs = totalSec % 60L;
        if (days > 0) return days + "d " + hours + "h " + mins + "m";
        if (hours > 0) return hours + "h " + mins + "m " + secs + "s";
        return mins + "m " + secs + "s";
    }

    private static String escapeHtml(String input) {
        if (input == null) return "";
        return input.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String sanitizeError(String msg, String token) {
        if (msg == null || msg.isEmpty()) return "Unknown network error";
        if (token != null && !token.isEmpty()) {
            return msg.replace(token, "[REDACTED]");
        }
        return msg;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String readStream(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
