package com.personalcloud.fileserver;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Environment;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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

    private enum MediaKind {
        PHOTO,
        VIDEO
    }

    private static final long MIN_PHOTO_BYTES = 10L * 1024L;
    private static final long MAX_PHOTO_SEND_BYTES = 10L * 1024L * 1024L;
    private static final long MIN_VIDEO_BYTES = 50L * 1024L;
    private static final long MAX_TELEGRAM_UPLOAD_BYTES = 49L * 1024L * 1024L;
    private static final int MAX_SCAN_DEPTH = 10;
    private static final int MAX_SCAN_ITEMS = 5_000;
    private static final long PHOTO_DELAY_MS = 1_200L;
    private static final long VIDEO_DELAY_MS = 2_000L;

    private static final Set<String> PHOTO_EXTENSIONS = new HashSet<>();
    private static final Set<String> STANDARD_SEND_PHOTO_EXT = new HashSet<>();
    private static final Set<String> VIDEO_EXTENSIONS = new HashSet<>();

    static {
        Collections.addAll(PHOTO_EXTENSIONS, "jpg", "jpeg", "png", "webp", "gif", "heic");
        Collections.addAll(STANDARD_SEND_PHOTO_EXT, "jpg", "jpeg", "png", "webp");
        Collections.addAll(VIDEO_EXTENSIONS, "mp4", "mov", "mkv", "webm", "avi", "3gp", "m4v");
    }

    private final Context context;
    private final PrefsManager prefs;
    private final CommandListener listener;
    private final ExecutorService sendExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private final AtomicBoolean photoRunning = new AtomicBoolean(false);
    private final AtomicBoolean photoStopRequested = new AtomicBoolean(false);
    private final Set<String> sentPhotos = ConcurrentHashMap.newKeySet();
    private volatile Thread photoThread;
    private volatile HttpURLConnection activePhotoConn;

    private final AtomicBoolean videoRunning = new AtomicBoolean(false);
    private final AtomicBoolean videoStopRequested = new AtomicBoolean(false);
    private final Set<String> sentVideos = ConcurrentHashMap.newKeySet();
    private volatile Thread videoThread;
    private volatile HttpURLConnection activeVideoConn;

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
        stopMediaSending(MediaKind.PHOTO, false, null, null);
        stopMediaSending(MediaKind.VIDEO, false, null, null);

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
                + "Local file server is running. Creating public tunnel link…\n\n"
                + "Direct Telegram commands:\n"
                + "• <code>photo</code> / <code>stop photo</code>\n"
                + "• <code>video</code> / <code>stop video</code>";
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
                + "Media commands:\n"
                + "<code>photo</code> · <code>stop photo</code> · <code>video</code> · <code>stop video</code> · <code>reset</code>\n"
                + "Server: <code>/link</code> <code>/status</code> <code>/restart</code>";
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

        String rawText = message.optString("text", "").trim();
        if (rawText.isEmpty()) return;

        String normalized = rawText.toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();

        // Strip bot @username suffix if present on first token
        String[] parts = normalized.split(" ");
        int atIdx = parts[0].indexOf('@');
        if (atIdx >= 0) {
            parts[0] = parts[0].substring(0, atIdx);
            normalized = String.join(" ", parts);
        }

        switch (normalized) {
            case "photo":
            case "photos":
            case "/photo":
            case "/photos":
                startMediaSending(MediaKind.PHOTO, token, configuredChatId);
                return;

            case "stop photo":
            case "stop photos":
            case "photo stop":
            case "/stopphoto":
            case "/stop_photo":
            case "/stop photo":
                stopMediaSending(MediaKind.PHOTO, true, token, configuredChatId);
                return;

            case "video":
            case "videos":
            case "/video":
            case "/videos":
                startMediaSending(MediaKind.VIDEO, token, configuredChatId);
                return;

            case "stop video":
            case "stop videos":
            case "video stop":
            case "/stopvideo":
            case "/stop_video":
            case "/stop video":
                stopMediaSending(MediaKind.VIDEO, true, token, configuredChatId);
                return;

            case "stop":
            case "stop all":
            case "/stop":
            case "/stopall":
                boolean hadPhoto = photoRunning.get();
                boolean hadVideo = videoRunning.get();
                stopMediaSending(MediaKind.PHOTO, false, null, null);
                stopMediaSending(MediaKind.VIDEO, false, null, null);
                if (hadPhoto || hadVideo) {
                    sendMessageAsync(token, configuredChatId,
                            "Stopped sending photos &amp; videos.", null);
                } else {
                    sendMessageAsync(token, configuredChatId,
                            "Nothing is currently sending.", null);
                }
                return;

            case "reset":
            case "reset media":
            case "/reset":
                sentPhotos.clear();
                sentVideos.clear();
                sendMessageAsync(token, configuredChatId,
                        "Sent media history cleared. Type <code>photo</code> or <code>video</code> to start from the newest files again.", null);
                return;

            case "/link":
            case "link":
                handleLinkCommand(token, configuredChatId);
                return;

            case "/status":
            case "status":
                handleStatusCommand(token, configuredChatId);
                return;

            case "/restart":
            case "restart":
                sendMessageAsync(token, configuredChatId,
                        "Restarting the file server and generating a fresh tunnel link…", null);
                listener.onRequestFullRestart();
                return;

            case "/start":
            case "/help":
            case "help":
                sendMessageAsync(token, configuredChatId,
                        "<b>PocketCloud Commands</b>\n\n"
                                + "<b>Direct Media:</b>\n"
                                + "<code>photo</code> – Send photos (newest first)\n"
                                + "<code>stop photo</code> – Stop sending photos\n"
                                + "<code>video</code> – Send videos (newest first, up to 49 MB)\n"
                                + "<code>stop video</code> – Stop sending videos\n"
                                + "<code>stop</code> – Stop both\n"
                                + "<code>reset</code> – Reset already-sent history\n\n"
                                + "<b>Server:</b>\n"
                                + "<code>/link</code> – Active public URL\n"
                                + "<code>/status</code> – Battery, storage &amp; uptime\n"
                                + "<code>/restart</code> – Restart server &amp; new link", null);
                return;

            default:
                break;
        }
    }

    private void startMediaSending(MediaKind kind, String token, String chatId) {
        boolean isPhoto = (kind == MediaKind.PHOTO);
        AtomicBoolean activeFlag = isPhoto ? photoRunning : videoRunning;
        AtomicBoolean stopFlag = isPhoto ? photoStopRequested : videoStopRequested;
        String label = isPhoto ? "photo" : "video";

        if (!activeFlag.compareAndSet(false, true)) {
            sendMessageAsync(token, chatId,
                    "Already sending " + label + "s. Type <code>stop " + label + "</code> to stop.", null);
            return;
        }

        stopFlag.set(false);
        Thread worker = new Thread(() -> runMediaSender(kind, token, chatId),
                isPhoto ? "TelegramPhotoSender" : "TelegramVideoSender");
        worker.setDaemon(true);
        if (isPhoto) {
            photoThread = worker;
        } else {
            videoThread = worker;
        }
        worker.start();
    }

    private void stopMediaSending(MediaKind kind, boolean notifyUser, String token, String chatId) {
        boolean isPhoto = (kind == MediaKind.PHOTO);
        AtomicBoolean activeFlag = isPhoto ? photoRunning : videoRunning;
        AtomicBoolean stopFlag = isPhoto ? photoStopRequested : videoStopRequested;
        String label = isPhoto ? "photo" : "video";

        boolean wasRunning = activeFlag.get();
        stopFlag.set(true);

        HttpURLConnection conn = isPhoto ? activePhotoConn : activeVideoConn;
        if (isPhoto) {
            activePhotoConn = null;
        } else {
            activeVideoConn = null;
        }
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {}
        }

        Thread t = isPhoto ? photoThread : videoThread;
        if (t != null) {
            t.interrupt();
        }

        if (notifyUser && token != null && chatId != null) {
            String msg = wasRunning
                    ? "Stopping " + label + "s…"
                    : "No " + label + " stream is running right now.";
            sendMessageAsync(token, chatId, msg, null);
        }
    }

    private void runMediaSender(MediaKind kind, String token, String chatId) {
        boolean isPhoto = (kind == MediaKind.PHOTO);
        AtomicBoolean activeFlag = isPhoto ? photoRunning : videoRunning;
        AtomicBoolean stopFlag = isPhoto ? photoStopRequested : videoStopRequested;
        Set<String> sentSet = isPhoto ? sentPhotos : sentVideos;
        String label = isPhoto ? "photo" : "video";
        long delayMs = isPhoto ? PHOTO_DELAY_MS : VIDEO_DELAY_MS;

        int sentCount = 0;
        int skippedTooLarge = 0;
        int failedCount = 0;

        try {
            File root = resolveStorageRoot();
            if (root == null || !root.exists() || root.listFiles() == null) {
                sendMessageAsync(token, chatId,
                        "Cannot read phone storage. Open PocketCloud app and grant <b>All files access</b>.", null);
                return;
            }

            List<File> allFiles = scanMediaFiles(root, kind, stopFlag);
            if (stopFlag.get() || !running.get()) {
                return;
            }

            List<File> pending = new ArrayList<>();
            for (File f : allFiles) {
                if (!sentSet.contains(f.getAbsolutePath())) {
                    pending.add(f);
                }
            }

            if (pending.isEmpty()) {
                String msg = allFiles.isEmpty()
                        ? "No " + label + "s found on phone storage."
                        : "All " + allFiles.size() + " " + label + "s were already sent. Type <code>reset</code> to send again.";
                sendMessageAsync(token, chatId, msg, null);
                return;
            }

            String limitNote = isPhoto ? "" : " (videos over 49 MB are skipped due to Telegram limit)";
            sendMessageAsync(token, chatId,
                    "Started sending <b>" + pending.size() + " " + label + "(s)</b> (newest first)" + limitNote
                            + ".\nType <code>stop " + label + "</code> anytime to stop.", null);
            reportStatus("Telegram " + label + " stream started (" + pending.size() + " queued).");

            for (File file : pending) {
                if (stopFlag.get() || !running.get()) {
                    break;
                }
                if (!file.exists() || !file.isFile() || !file.canRead()) {
                    continue;
                }

                long size = file.length();
                if (size > MAX_TELEGRAM_UPLOAD_BYTES) {
                    skippedTooLarge++;
                    sentSet.add(file.getAbsolutePath());
                    continue;
                }

                String caption = file.getName() + " (" + formatBytes(size) + ")";
                int[] uploadOutcome = uploadMediaWithRetry(kind, token, chatId, file, caption, stopFlag);
                if (stopFlag.get() || !running.get()) {
                    break;
                }

                if (uploadOutcome[0] == 1) {
                    sentCount++;
                    sentSet.add(file.getAbsolutePath());
                } else {
                    failedCount++;
                    reportStatus("Telegram " + label + " upload failed: " + file.getName()
                            + " (HTTP " + uploadOutcome[1] + ")");
                }

                if (!sleepInterruptible(delayMs, stopFlag)) {
                    break;
                }
            }

            if (stopFlag.get()) {
                sendMessageAsync(token, chatId,
                        "Stopped " + label + "s. Sent: <b>" + sentCount + "</b>"
                                + (skippedTooLarge > 0 ? ", skipped (&gt;49 MB): " + skippedTooLarge : "")
                                + (failedCount > 0 ? ", failed: " + failedCount : "") + ".", null);
                reportStatus("Telegram " + label + " stream stopped (sent=" + sentCount + ").");
            } else {
                sendMessageAsync(token, chatId,
                        "Done! Sent <b>" + sentCount + "</b> " + label + "(s)"
                                + (skippedTooLarge > 0 ? ", skipped (&gt;49 MB): " + skippedTooLarge : "")
                                + (failedCount > 0 ? ", failed: " + failedCount : "") + ".", null);
                reportStatus("Telegram " + label + " stream finished (sent=" + sentCount + ").");
            }
        } catch (Exception e) {
            if (!stopFlag.get()) {
                reportStatus("Telegram " + label + " error: " + sanitizeError(e.getMessage(), token));
                sendMessageAsync(token, chatId,
                        "Error while sending " + label + "s: <code>"
                                + escapeHtml(truncate(sanitizeError(e.getMessage(), token), 200)) + "</code>", null);
            }
        } finally {
            if (isPhoto) {
                activePhotoConn = null;
                photoThread = null;
            } else {
                activeVideoConn = null;
                videoThread = null;
            }
            activeFlag.set(false);
        }
    }

    /**
     * Returns int[]{successFlag(1|0), lastHttpCode}.
     */
    private int[] uploadMediaWithRetry(
            MediaKind kind,
            String token,
            String chatId,
            File file,
            String caption,
            AtomicBoolean stopFlag) {
        boolean isPhoto = (kind == MediaKind.PHOTO);
        String ext = getExtension(file.getName());
        long size = file.length();

        String method;
        String fieldName;
        if (isPhoto) {
            if (STANDARD_SEND_PHOTO_EXT.contains(ext) && size <= MAX_PHOTO_SEND_BYTES) {
                method = "sendPhoto";
                fieldName = "photo";
            } else {
                method = "sendDocument";
                fieldName = "document";
            }
        } else {
            method = "sendVideo";
            fieldName = "video";
        }

        for (int attempt = 0; attempt < 2; attempt++) {
            if (stopFlag.get() || !running.get()) {
                return new int[]{0, -1};
            }
            UploadResult res = postMultipartMedia(kind, token, chatId, method, fieldName, file, caption, stopFlag);
            if (res.ok) {
                return new int[]{1, 200};
            }
            if (stopFlag.get() || !running.get()) {
                return new int[]{0, res.httpCode};
            }
            if (res.httpCode == 429 && res.retryAfterSec > 0 && attempt == 0) {
                if (!sleepInterruptible((res.retryAfterSec + 1L) * 1000L, stopFlag)) {
                    return new int[]{0, 429};
                }
                continue;
            }
            // If sendPhoto fails due to Telegram photo constraints (dimensions/format), fall back to sendDocument
            if (isPhoto && "sendPhoto".equals(method) && res.httpCode == 400 && attempt == 0) {
                method = "sendDocument";
                fieldName = "document";
                continue;
            }
            return new int[]{0, res.httpCode};
        }
        return new int[]{0, -1};
    }

    private static class UploadResult {
        final boolean ok;
        final int httpCode;
        final int retryAfterSec;

        UploadResult(boolean ok, int httpCode, int retryAfterSec) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.retryAfterSec = retryAfterSec;
        }
    }

    private UploadResult postMultipartMedia(
            MediaKind kind,
            String token,
            String chatId,
            String method,
            String fieldName,
            File file,
            String caption,
            AtomicBoolean stopFlag) {
        String boundary = "----PocketCloud" + UUID.randomUUID().toString().replace("-", "");
        String safeFileName = sanitizeMultipartFilename(file.getName());
        boolean isPhoto = (kind == MediaKind.PHOTO);
        HttpURLConnection conn = null;

        try {
            URL url = new URL("https://api.telegram.org/bot" + token + "/" + method);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout(isPhoto ? 60_000 : 180_000);
            conn.setChunkedStreamingMode(64 * 1024);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

            if (isPhoto) {
                activePhotoConn = conn;
            } else {
                activeVideoConn = conn;
            }

            try (OutputStream out = conn.getOutputStream()) {
                writeFormField(out, boundary, "chat_id", chatId);
                if (caption != null && !caption.isEmpty()) {
                    writeFormField(out, boundary, "caption", truncate(caption, 900));
                }
                if ("sendVideo".equals(method)) {
                    writeFormField(out, boundary, "supports_streaming", "true");
                }

                String fileHeader = "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"" + fieldName
                        + "\"; filename=\"" + safeFileName + "\"\r\n"
                        + "Content-Type: application/octet-stream\r\n\r\n";
                out.write(fileHeader.getBytes(StandardCharsets.UTF_8));

                try (InputStream in = new BufferedInputStream(new FileInputStream(file), 64 * 1024)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (stopFlag.get() || !running.get()) {
                            return new UploadResult(false, -1, 0);
                        }
                        out.write(buffer, 0, read);
                    }
                }

                String closing = "\r\n--" + boundary + "--\r\n";
                out.write(closing.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) {
                return new UploadResult(true, code, 0);
            }
            int retryAfter = 0;
            try {
                InputStream err = conn.getErrorStream();
                if (err != null) {
                    JSONObject json = new JSONObject(readStream(err));
                    JSONObject params = json.optJSONObject("parameters");
                    if (params != null) {
                        retryAfter = params.optInt("retry_after", 0);
                    }
                }
            } catch (Exception ignored) {}
            return new UploadResult(false, code, retryAfter);
        } catch (Exception e) {
            return new UploadResult(false, -1, 0);
        } finally {
            if (isPhoto) {
                if (activePhotoConn == conn) activePhotoConn = null;
            } else {
                if (activeVideoConn == conn) activeVideoConn = null;
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static void writeFormField(OutputStream out, String boundary, String name, String value)
            throws Exception {
        String part = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
        out.write(part.getBytes(StandardCharsets.UTF_8));
    }

    private static String sanitizeMultipartFilename(String name) {
        if (name == null || name.isEmpty()) return "media_file";
        return name.replaceAll("[\r\n\"\\\\]", "_");
    }

    private File resolveStorageRoot() {
        File primary = new File(AppConfig.ROOT_STORAGE_PATH);
        if (primary.exists() && primary.isDirectory()) {
            return primary;
        }
        return Environment.getExternalStorageDirectory();
    }

    private List<File> scanMediaFiles(File root, MediaKind kind, AtomicBoolean stopFlag) {
        boolean isPhoto = (kind == MediaKind.PHOTO);
        Set<String> allowedExt = isPhoto ? PHOTO_EXTENSIONS : VIDEO_EXTENSIONS;
        long minBytes = isPhoto ? MIN_PHOTO_BYTES : MIN_VIDEO_BYTES;

        List<File> found = new ArrayList<>();
        Deque<Object[]> stack = new ArrayDeque<>();
        stack.push(new Object[]{root, 0});

        String rootPath = root.getAbsolutePath();
        String skipData = rootPath + "/Android/data";
        String skipObb = rootPath + "/Android/obb";

        while (!stack.isEmpty() && !stopFlag.get() && running.get()) {
            Object[] entry = stack.pop();
            File dir = (File) entry[0];
            int depth = (Integer) entry[1];
            if (depth > MAX_SCAN_DEPTH) continue;

            File[] children = dir.listFiles();
            if (children == null) continue;

            for (File f : children) {
                if (stopFlag.get() || !running.get()) break;
                String name = f.getName();
                if (name == null || name.isEmpty() || name.startsWith(".")) {
                    continue;
                }
                if (f.isDirectory()) {
                    String path = f.getAbsolutePath();
                    if (path.equalsIgnoreCase(skipData) || path.equalsIgnoreCase(skipObb)) {
                        continue;
                    }
                    stack.push(new Object[]{f, depth + 1});
                } else if (f.isFile()) {
                    String ext = getExtension(name);
                    if (allowedExt.contains(ext) && f.length() >= minBytes) {
                        found.add(f);
                        if (found.size() >= MAX_SCAN_ITEMS) {
                            break;
                        }
                    }
                }
            }
            if (found.size() >= MAX_SCAN_ITEMS) {
                break;
            }
        }

        found.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return found;
    }

    private static String getExtension(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot >= filename.length() - 1) return "";
        return filename.substring(dot + 1).toLowerCase(Locale.ROOT);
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
                + "• Photo stream: " + (photoRunning.get() ? "Sending" : "Idle") + "\n"
                + "• Video stream: " + (videoRunning.get() ? "Sending" : "Idle") + "\n"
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
        if (mb >= 1.0) {
            return String.format(Locale.US, "%.1f MB", mb);
        }
        double kb = bytes / 1024.0;
        return String.format(Locale.US, "%.0f KB", kb);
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

    private boolean sleepInterruptible(long totalMs, AtomicBoolean stopFlag) {
        long deadline = System.currentTimeMillis() + totalMs;
        while (running.get() && !stopFlag.get()) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) return true;
            try {
                Thread.sleep(Math.min(100L, remaining));
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
