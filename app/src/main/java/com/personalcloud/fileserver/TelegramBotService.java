package com.personalcloud.fileserver;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.BatteryManager;
import android.os.Environment;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class TelegramBotService {

    public interface CommandListener {
        long getBotUptimeMs();
        void onRequestRestart();
        void onTelegramStatus(String statusMessage);
        void onMediaStreamFinished(String kindLabel, int sentFiles, int sentParts,
                                    int failedCount, boolean stopped);
    }

    public interface SendCallback {
        void onResult(boolean ok, String detail);
    }

    private enum MediaKind {
        PHOTO,
        VIDEO,
        AUDIO
    }

    private static final long MIN_PHOTO_BYTES = 10L * 1024L;
    private static final long MAX_PHOTO_SEND_BYTES = 10L * 1024L * 1024L;
    private static final long MIN_VIDEO_BYTES = 50L * 1024L;
    private static final long MIN_AUDIO_BYTES = 10L * 1024L;
    private static final long MAX_TELEGRAM_UPLOAD_BYTES = 49L * 1024L * 1024L;
    private static final long SPLIT_TARGET_BYTES = 44L * 1024L * 1024L;
    private static final long RAW_CHUNK_BYTES = 46L * 1024L * 1024L;
    private static final int MAX_SCAN_DEPTH = 10;
    private static final int MAX_SCAN_ITEMS = 5_000;
    private static final long PHOTO_DELAY_MS = 1_200L;
    private static final long VIDEO_DELAY_MS = 2_000L;
    private static final long AUDIO_DELAY_MS = 1_500L;

    private static final Set<String> PHOTO_EXTENSIONS = new HashSet<>();
    private static final Set<String> STANDARD_SEND_PHOTO_EXT = new HashSet<>();
    private static final Set<String> VIDEO_EXTENSIONS = new HashSet<>();
    private static final Set<String> MP4_SPLITTABLE_EXT = new HashSet<>();
    private static final Set<String> AUDIO_EXTENSIONS = new HashSet<>();
    private static final Set<String> DOC_EXTENSIONS = new HashSet<>();

    static {
        Collections.addAll(PHOTO_EXTENSIONS, "jpg", "jpeg", "png", "webp", "gif", "heic");
        Collections.addAll(STANDARD_SEND_PHOTO_EXT, "jpg", "jpeg", "png", "webp");
        Collections.addAll(VIDEO_EXTENSIONS, "mp4", "mov", "mkv", "webm", "avi", "3gp", "m4v");
        Collections.addAll(MP4_SPLITTABLE_EXT, "mp4", "mov", "3gp", "m4v");
        Collections.addAll(AUDIO_EXTENSIONS, "mp3", "m4a", "wav", "ogg", "aac", "flac", "opus", "amr");
        Collections.addAll(DOC_EXTENSIONS, "pdf", "doc", "docx", "txt", "zip", "rar", "7z", "apk", "xls", "xlsx", "ppt", "pptx", "csv");
    }

    private static final int MAX_SUMMARY_SCAN_ITEMS = 25_000;

    private final Context context;
    private final PrefsManager prefs;
    private final CommandListener listener;
    private final ExecutorService sendExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean summaryScanning = new AtomicBoolean(false);

    private final MediaStreamState photoState = new MediaStreamState(MediaKind.PHOTO, "photo", "TelegramPhotoSender", PHOTO_DELAY_MS);
    private final MediaStreamState videoState = new MediaStreamState(MediaKind.VIDEO, "video", "TelegramVideoSender", VIDEO_DELAY_MS);
    private final MediaStreamState audioState = new MediaStreamState(MediaKind.AUDIO, "audio", "TelegramAudioSender", AUDIO_DELAY_MS);

    private volatile Thread pollThread;
    private volatile HttpURLConnection activePollConn;
    private volatile long lastUpdateId = 0;

    private static final class MediaStreamState {
        final MediaKind kind;
        final String label;
        final String threadName;
        final long delayMs;
        final AtomicBoolean active = new AtomicBoolean(false);
        final AtomicBoolean stopRequested = new AtomicBoolean(false);
        final Set<String> sentPaths = ConcurrentHashMap.newKeySet();
        volatile Thread thread;
        volatile HttpURLConnection activeConn;

        MediaStreamState(MediaKind kind, String label, String threadName, long delayMs) {
            this.kind = kind;
            this.label = label;
            this.threadName = threadName;
            this.delayMs = delayMs;
        }
    }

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

        reportStatus("Telegram polling started.");
        pollThread = new Thread(this::pollLoop, "TelegramBotPolling");
        pollThread.setDaemon(true);
        pollThread.start();
    }

    public void stopPolling() {
        running.set(false);
        stopMediaSending(photoState, false, null, null);
        stopMediaSending(videoState, false, null, null);
        stopMediaSending(audioState, false, null, null);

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

    public void sendBotStartedAlert() {
        String token = prefs.getTelegramBotToken();
        String chatId = prefs.getTelegramChatId();
        if (!AppConfig.isTelegramConfigured(token, chatId)) {
            return;
        }
        String html = "<b>PocketCloud Online</b>\n\n"
                + "Commands:\n"
                + "• <code>files</code> – File counts &amp; sizes\n"
                + "• <code>photo</code> / <code>stop photo</code>\n"
                + "• <code>video</code> / <code>stop video</code> (auto-splits &gt;49 MB)\n"
                + "• <code>audio</code> / <code>stop audio</code> (mp3/voice)\n"
                + "• <code>stop</code> · <code>reset</code> · <code>/status</code>";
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
                    "<b>PocketCloud Connected!</b>\nSend <code>photo</code>, <code>video</code>, or <code>audio</code> directly here.");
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
            reportStatus("Ignored unauthorized command.");
            return;
        }

        String rawText = message.optString("text", "").trim();
        if (rawText.isEmpty()) return;

        String normalized = rawText.toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();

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
                startMediaSending(photoState, token, configuredChatId);
                return;

            case "stop photo":
            case "stop photos":
            case "photo stop":
            case "/stopphoto":
            case "/stop_photo":
            case "/stop photo":
                stopMediaSending(photoState, true, token, configuredChatId);
                return;

            case "video":
            case "videos":
            case "/video":
            case "/videos":
                startMediaSending(videoState, token, configuredChatId);
                return;

            case "stop video":
            case "stop videos":
            case "video stop":
            case "/stopvideo":
            case "/stop_video":
            case "/stop video":
                stopMediaSending(videoState, true, token, configuredChatId);
                return;

            case "audio":
            case "audios":
            case "voice":
            case "voices":
            case "mp3":
            case "/audio":
            case "/voice":
            case "/mp3":
                startMediaSending(audioState, token, configuredChatId);
                return;

            case "stop audio":
            case "stop audios":
            case "audio stop":
            case "stop voice":
            case "stop voices":
            case "voice stop":
            case "stop mp3":
            case "/stopaudio":
            case "/stop_audio":
            case "/stopvoice":
            case "/stop_voice":
                stopMediaSending(audioState, true, token, configuredChatId);
                return;

            case "stop":
            case "stop all":
            case "/stop":
            case "/stopall":
                boolean any = photoState.active.get() || videoState.active.get() || audioState.active.get();
                stopMediaSending(photoState, false, null, null);
                stopMediaSending(videoState, false, null, null);
                stopMediaSending(audioState, false, null, null);
                sendMessageAsync(token, configuredChatId,
                        any ? "Stopped all active media streams." : "Nothing is currently sending.",
                        null);
                return;

            case "reset":
            case "reset media":
            case "/reset":
                photoState.sentPaths.clear();
                videoState.sentPaths.clear();
                audioState.sentPaths.clear();
                sendMessageAsync(token, configuredChatId,
                        "History cleared. Type <code>photo</code>, <code>video</code>, or <code>audio</code> to start from the newest files again.",
                        null);
                return;

            case "files":
            case "file":
            case "/files":
            case "/file":
            case "count":
            case "/count":
            case "stats":
            case "/stats":
            case "info":
            case "/info":
                handleFilesSummaryCommand(token, configuredChatId);
                return;

            case "/status":
            case "status":
                handleStatusCommand(token, configuredChatId);
                return;

            case "/restart":
            case "restart":
                sendMessageAsync(token, configuredChatId, "Restarting Telegram bot…", null);
                listener.onRequestRestart();
                return;

            case "/start":
            case "/help":
            case "help":
                sendMessageAsync(token, configuredChatId,
                        "<b>PocketCloud Telegram Commands</b>\n\n"
                                + "<code>files</code> / <code>count</code> / <code>stats</code> – Total photos, videos, audio &amp; more\n"
                                + "<code>photo</code> / <code>stop photo</code> – Photos\n"
                                + "<code>video</code> / <code>stop video</code> – Videos (large videos auto-split into parts)\n"
                                + "<code>audio</code> / <code>voice</code> / <code>mp3</code> – Audio &amp; voice files\n"
                                + "<code>stop audio</code> / <code>stop voice</code> – Stop audio\n"
                                + "<code>stop</code> – Stop all\n"
                                + "<code>reset</code> – Reset already-sent history\n"
                                + "<code>/status</code> – Battery, storage &amp; uptime\n"
                                + "<code>/restart</code> – Restart bot",
                        null);
                return;

            default:
                break;
        }
    }

    private void startMediaSending(MediaStreamState state, String token, String chatId) {
        if (!state.active.compareAndSet(false, true)) {
            sendMessageAsync(token, chatId,
                    "Already sending " + state.label + "s. Type <code>stop " + state.label + "</code> to stop.",
                    null);
            return;
        }

        state.stopRequested.set(false);
        Thread worker = new Thread(() -> runMediaSender(state, token, chatId), state.threadName);
        worker.setDaemon(true);
        state.thread = worker;
        worker.start();
    }

    private void stopMediaSending(MediaStreamState state, boolean notifyUser, String token, String chatId) {
        boolean wasRunning = state.active.get();
        state.stopRequested.set(true);

        HttpURLConnection conn = state.activeConn;
        state.activeConn = null;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {}
        }

        Thread t = state.thread;
        if (t != null) {
            t.interrupt();
        }

        if (notifyUser && token != null && chatId != null) {
            sendMessageAsync(token, chatId,
                    wasRunning ? "Stopping " + state.label + "s…" : "No " + state.label + " stream is running.",
                    null);
        }
    }

    private void runMediaSender(MediaStreamState state, String token, String chatId) {
        int sentFiles = 0;
        int sentParts = 0;
        int failedCount = 0;

        try {
            File root = resolveStorageRoot();
            if (root == null || !root.exists() || root.listFiles() == null) {
                sendMessageAsync(token, chatId,
                        "Cannot read storage. Open PocketCloud and grant <b>All files access</b>.", null);
                return;
            }

            List<File> allFiles = scanMediaFiles(root, state.kind, state.stopRequested);
            if (state.stopRequested.get() || !running.get()) {
                return;
            }

            List<File> pending = new ArrayList<>();
            for (File f : allFiles) {
                if (!state.sentPaths.contains(f.getAbsolutePath())) {
                    pending.add(f);
                }
            }

            if (pending.isEmpty()) {
                String msg = allFiles.isEmpty()
                        ? "No " + state.label + "s found on storage."
                        : "All " + allFiles.size() + " " + state.label + "s were already sent. Type <code>reset</code> to resend.";
                sendMessageAsync(token, chatId, msg, null);
                return;
            }

            String extraNote = state.kind == MediaKind.VIDEO
                    ? " (large videos auto-split into parts ≤ 46 MB)"
                    : (state.kind == MediaKind.AUDIO ? " (MP3/audio player)" : "");
            sendMessageAsync(token, chatId,
                    "Sending <b>" + pending.size() + " " + state.label + "(s)</b> (newest first)" + extraNote
                            + ".\nType <code>stop " + state.label + "</code> to stop.", null);
            reportStatus("Sending " + state.label + "s (" + pending.size() + " queued).");

            for (File file : pending) {
                if (state.stopRequested.get() || !running.get()) {
                    break;
                }
                if (!file.exists() || !file.isFile() || !file.canRead()) {
                    continue;
                }

                long size = file.length();
                if (size <= MAX_TELEGRAM_UPLOAD_BYTES) {
                    String caption = file.getName() + " (" + formatBytes(size) + ")";
                    int[] outcome = uploadMediaWithRetry(state, token, chatId, file, caption, false);
                    if (state.stopRequested.get() || !running.get()) {
                        break;
                    }
                    if (outcome[0] == 1) {
                        sentFiles++;
                        sentParts++;
                        state.sentPaths.add(file.getAbsolutePath());
                    } else {
                        failedCount++;
                        reportStatus("Failed " + state.label + ": " + file.getName() + " (HTTP " + outcome[1] + ")");
                    }
                } else {
                    // File exceeds Telegram's 50 MB limit -> split into playable MP4 parts (or raw chunks fallback)
                    int partsSent = splitAndSendLargeFile(state, token, chatId, file);
                    if (state.stopRequested.get() || !running.get()) {
                        break;
                    }
                    if (partsSent > 0) {
                        sentFiles++;
                        sentParts += partsSent;
                        state.sentPaths.add(file.getAbsolutePath());
                    } else {
                        failedCount++;
                        reportStatus("Failed splitting/sending " + file.getName());
                    }
                }

                if (!sleepInterruptible(state.delayMs, state.stopRequested)) {
                    break;
                }
            }

            String summary = (state.stopRequested.get() ? "Stopped " : "Done! Sent ")
                    + state.label + "(s): <b>" + sentFiles + "</b>"
                    + (sentParts > sentFiles ? " (" + sentParts + " parts total)" : "")
                    + (failedCount > 0 ? ", failed: " + failedCount : "") + ".";
            sendMessageAsync(token, chatId, summary, null);
            reportStatus((state.stopRequested.get() ? "Stopped " : "Finished ")
                    + state.label + " stream (files=" + sentFiles + ", parts=" + sentParts + ").");
            if (listener != null && sentFiles > 0) {
                listener.onMediaStreamFinished(state.label, sentFiles, sentParts,
                        failedCount, state.stopRequested.get());
            }
        } catch (Exception e) {
            if (!state.stopRequested.get()) {
                reportStatus(state.label + " error: " + sanitizeError(e.getMessage(), token));
                sendMessageAsync(token, chatId,
                        "Error sending " + state.label + "s: <code>"
                                + escapeHtml(truncate(sanitizeError(e.getMessage(), token), 200)) + "</code>", null);
            }
        } finally {
            state.activeConn = null;
            state.thread = null;
            state.active.set(false);
        }
    }

    /**
     * Splits files larger than 49 MB into ≤46 MB parts and sends each part immediately,
     * deleting temp files as soon as they are uploaded.
     */
    private int splitAndSendLargeFile(MediaStreamState state, String token, String chatId, File source) {
        long size = source.length();
        int estimatedParts = (int) Math.max(2, Math.ceil((double) size / SPLIT_TARGET_BYTES));
        sendMessageAsync(token, chatId,
                "Splitting large file: <b>" + escapeHtml(source.getName()) + "</b> ("
                        + formatBytes(size) + ") into ~" + estimatedParts + " parts…", null);
        reportStatus("Splitting " + source.getName() + " (" + formatBytes(size) + ")…");

        String ext = getExtension(source.getName());
        if (state.kind == MediaKind.VIDEO && MP4_SPLITTABLE_EXT.contains(ext)) {
            int mp4Result = splitAndSendMp4Parts(state, token, chatId, source);
            if (mp4Result > 0 || state.stopRequested.get() || !running.get()) {
                return mp4Result;
            }
            reportStatus("MP4 remux fallback -> sending raw parts for " + source.getName());
        }

        return splitAndSendRawChunks(state, token, chatId, source);
    }

    /**
     * Zero-dependency, zero-reencode MP4 keyframe splitter using Android's built-in
     * MediaExtractor + MediaMuxer so each part is a standalone playable MP4 ≤ 48 MB.
     * Returns number of parts sent, or -1 if fallback to raw chunks is needed (before any part is sent).
     */
    private int splitAndSendMp4Parts(MediaStreamState state, String token, String chatId, File source) {
        File cacheDir = new File(context.getCacheDir(), "tg_split");
        if (!cacheDir.exists() && !cacheDir.mkdirs()) {
            return -1;
        }

        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        File currentPartFile = null;
        int sentParts = 0;

        try {
            extractor.setDataSource(source.getAbsolutePath());
            int trackCount = extractor.getTrackCount();
            List<Integer> selectedTracks = new ArrayList<>();
            Map<Integer, MediaFormat> trackFormats = new HashMap<>();
            int videoTrackIdx = -1;
            int rotationHint = 0;
            int maxInputSize = 1024 * 1024;

            for (int i = 0; i < trackCount; i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/")) {
                    selectedTracks.add(i);
                    trackFormats.put(i, format);
                    if (videoTrackIdx == -1) {
                        videoTrackIdx = i;
                        if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                            rotationHint = format.getInteger(MediaFormat.KEY_ROTATION);
                        }
                    }
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxInputSize = Math.max(maxInputSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                    }
                } else if (mime.startsWith("audio/")) {
                    selectedTracks.add(i);
                    trackFormats.put(i, format);
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxInputSize = Math.max(maxInputSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                    }
                }
            }

            if (videoTrackIdx == -1 || selectedTracks.isEmpty()) {
                return -1;
            }

            for (int t : selectedTracks) {
                extractor.selectTrack(t);
            }

            ByteBuffer buffer = ByteBuffer.allocateDirect(Math.min(maxInputSize, 4 * 1024 * 1024));
            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            Map<Integer, Integer> muxerTrackMap = new HashMap<>();
            Map<Integer, Long> lastPtsByTrack = new HashMap<>();

            int partIndex = 1;
            String stem = stripExtension(source.getName());
            long partStartTimeUs = -1L;
            long partBytesEstimate = 0L;

            while (!state.stopRequested.get() && running.get()) {
                int sampleSize = extractor.readSampleData(buffer, 0);
                if (sampleSize < 0) {
                    break;
                }

                int trackIdx = extractor.getSampleTrackIndex();
                if (!trackFormats.containsKey(trackIdx)) {
                    extractor.advance();
                    continue;
                }

                long sampleTimeUs = extractor.getSampleTime();
                int sampleFlags = extractor.getSampleFlags();
                boolean isSyncFrame = (trackIdx == videoTrackIdx)
                        && (sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;

                // Rotate cleanly to a new MP4 part at a video keyframe boundary
                if (muxer != null && isSyncFrame && partBytesEstimate >= SPLIT_TARGET_BYTES) {
                    muxer.stop();
                    muxer.release();
                    muxer = null;

                    if (currentPartFile.length() > MAX_TELEGRAM_UPLOAD_BYTES) {
                        safeDelete(currentPartFile);
                        currentPartFile = null;
                        return sentParts == 0 ? -1 : sentParts;
                    }

                    String caption = source.getName() + " · Part " + partIndex
                            + " (" + formatBytes(currentPartFile.length()) + ")";
                    int[] outcome = uploadMediaWithRetry(state, token, chatId, currentPartFile, caption, false);
                    safeDelete(currentPartFile);
                    currentPartFile = null;

                    if (outcome[0] == 1) {
                        sentParts++;
                    } else if (!state.stopRequested.get()) {
                        reportStatus("Failed " + caption + " (HTTP " + outcome[1] + ")");
                    }
                    if (!sleepInterruptible(state.delayMs, state.stopRequested)) {
                        break;
                    }
                    partIndex++;
                    partStartTimeUs = -1L;
                    partBytesEstimate = 0L;
                    lastPtsByTrack.clear();
                    muxerTrackMap.clear();
                }

                if (muxer == null) {
                    currentPartFile = new File(cacheDir, sanitizeFileStem(stem) + "_part" + partIndex + ".mp4");
                    safeDelete(currentPartFile);
                    muxer = new MediaMuxer(currentPartFile.getAbsolutePath(),
                            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                    if (rotationHint != 0) {
                        muxer.setOrientationHint(rotationHint);
                    }
                    for (int t : selectedTracks) {
                        int outIdx = muxer.addTrack(trackFormats.get(t));
                        muxerTrackMap.put(t, outIdx);
                    }
                    muxer.start();
                    partStartTimeUs = Math.max(0L, sampleTimeUs);
                }

                long relPts = Math.max(0L, sampleTimeUs - partStartTimeUs);
                Long prevPts = lastPtsByTrack.get(trackIdx);
                if (prevPts != null && relPts <= prevPts) {
                    relPts = prevPts + 1L;
                }
                lastPtsByTrack.put(trackIdx, relPts);

                int codecFlags = 0;
                if ((sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    codecFlags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
                }

                bufferInfo.offset = 0;
                bufferInfo.size = sampleSize;
                bufferInfo.presentationTimeUs = relPts;
                bufferInfo.flags = codecFlags;

                muxer.writeSampleData(muxerTrackMap.get(trackIdx), buffer, bufferInfo);
                partBytesEstimate += sampleSize;

                extractor.advance();
            }

            if (muxer != null) {
                try {
                    muxer.stop();
                } finally {
                    muxer.release();
                    muxer = null;
                }
                if (!state.stopRequested.get() && running.get()
                        && currentPartFile != null && currentPartFile.exists()
                        && currentPartFile.length() > 0) {
                    if (currentPartFile.length() <= MAX_TELEGRAM_UPLOAD_BYTES) {
                        String caption = source.getName() + " · Part " + partIndex + " (Final, "
                                + formatBytes(currentPartFile.length()) + ")";
                        int[] outcome = uploadMediaWithRetry(state, token, chatId, currentPartFile, caption, false);
                        if (outcome[0] == 1) {
                            sentParts++;
                        } else if (!state.stopRequested.get()) {
                            reportStatus("Failed " + caption + " (HTTP " + outcome[1] + ")");
                        }
                    }
                }
                safeDelete(currentPartFile);
                currentPartFile = null;
            }

            return sentParts;
        } catch (Exception e) {
            reportStatus("MP4 split error on " + source.getName() + ": " + e.getMessage());
            return sentParts == 0 ? -1 : sentParts;
        } finally {
            if (muxer != null) {
                try {
                    muxer.stop();
                } catch (Exception ignored) {}
                try {
                    muxer.release();
                } catch (Exception ignored) {}
            }
            try {
                extractor.release();
            } catch (Exception ignored) {}
            safeDelete(currentPartFile);
        }
    }

    /**
     * Fallback splitter for non-MP4 containers (MKV/AVI/WEBM) or huge audio files:
     * slices into ≤46 MB binary parts and sends via sendDocument.
     */
    private int splitAndSendRawChunks(MediaStreamState state, String token, String chatId, File source) {
        File cacheDir = new File(context.getCacheDir(), "tg_split");
        if (!cacheDir.exists() && !cacheDir.mkdirs()) {
            return 0;
        }

        long totalSize = source.length();
        int totalParts = (int) Math.ceil((double) totalSize / RAW_CHUNK_BYTES);
        int sentParts = 0;

        try (InputStream in = new BufferedInputStream(new FileInputStream(source), 64 * 1024)) {
            byte[] buf = new byte[64 * 1024];
            for (int partIdx = 1; partIdx <= totalParts && !state.stopRequested.get() && running.get(); partIdx++) {
                File chunkFile = new File(cacheDir, sanitizeFileStem(source.getName()) + ".part" + partIdx);
                long written = 0L;
                try (FileOutputStream out = new FileOutputStream(chunkFile)) {
                    while (written < RAW_CHUNK_BYTES && !state.stopRequested.get() && running.get()) {
                        int toRead = (int) Math.min(buf.length, RAW_CHUNK_BYTES - written);
                        int read = in.read(buf, 0, toRead);
                        if (read == -1) break;
                        out.write(buf, 0, read);
                        written += read;
                    }
                    out.flush();
                }

                if (written <= 0 || state.stopRequested.get() || !running.get()) {
                    safeDelete(chunkFile);
                    break;
                }

                String caption = source.getName() + " · Part " + partIdx + "/" + totalParts
                        + " (" + formatBytes(written) + ")";
                int[] outcome = uploadMediaWithRetry(state, token, chatId, chunkFile, caption, true);
                safeDelete(chunkFile);

                if (outcome[0] == 1) {
                    sentParts++;
                } else if (!state.stopRequested.get()) {
                    reportStatus("Failed chunk " + partIdx + "/" + totalParts + " (HTTP " + outcome[1] + ")");
                }

                if (partIdx < totalParts && !sleepInterruptible(state.delayMs, state.stopRequested)) {
                    break;
                }
            }
        } catch (Exception e) {
            reportStatus("Raw split error on " + source.getName() + ": " + e.getMessage());
        }
        return sentParts;
    }

    private int[] uploadMediaWithRetry(
            MediaStreamState state,
            String token,
            String chatId,
            File file,
            String caption,
            boolean forceDocument) {
        String method;
        String fieldName;
        if (forceDocument) {
            method = "sendDocument";
            fieldName = "document";
        } else if (state.kind == MediaKind.PHOTO) {
            String ext = getExtension(file.getName());
            if (STANDARD_SEND_PHOTO_EXT.contains(ext) && file.length() <= MAX_PHOTO_SEND_BYTES) {
                method = "sendPhoto";
                fieldName = "photo";
            } else {
                method = "sendDocument";
                fieldName = "document";
            }
        } else if (state.kind == MediaKind.VIDEO) {
            method = "sendVideo";
            fieldName = "video";
        } else {
            method = "sendAudio";
            fieldName = "audio";
        }

        for (int attempt = 0; attempt < 2; attempt++) {
            if (state.stopRequested.get() || !running.get()) {
                return new int[]{0, -1};
            }
            UploadResult res = postMultipartMedia(state, token, chatId, method, fieldName, file, caption);
            if (res.ok) {
                return new int[]{1, 200};
            }
            if (state.stopRequested.get() || !running.get()) {
                return new int[]{0, res.httpCode};
            }
            if (res.httpCode == 429 && res.retryAfterSec > 0 && attempt == 0) {
                if (!sleepInterruptible((res.retryAfterSec + 1L) * 1000L, state.stopRequested)) {
                    return new int[]{0, 429};
                }
                continue;
            }
            if ((method.equals("sendPhoto") || method.equals("sendAudio")) && res.httpCode == 400 && attempt == 0) {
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
            MediaStreamState state,
            String token,
            String chatId,
            String method,
            String fieldName,
            File file,
            String caption) {
        String boundary = "----PocketCloud" + UUID.randomUUID().toString().replace("-", "");
        String safeFileName = sanitizeMultipartFilename(file.getName());
        boolean isPhoto = (state.kind == MediaKind.PHOTO);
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
            state.activeConn = conn;

            try (OutputStream out = conn.getOutputStream()) {
                writeFormField(out, boundary, "chat_id", chatId);
                if (caption != null && !caption.isEmpty()) {
                    writeFormField(out, boundary, "caption", truncate(caption, 900));
                }
                if ("sendVideo".equals(method)) {
                    writeFormField(out, boundary, "supports_streaming", "true");
                }
                if ("sendAudio".equals(method)) {
                    writeFormField(out, boundary, "title", stripExtension(file.getName()));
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
                        if (state.stopRequested.get() || !running.get()) {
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
            if (state.activeConn == conn) {
                state.activeConn = null;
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

    private static String sanitizeFileStem(String name) {
        if (name == null || name.isEmpty()) return "part";
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String stripExtension(String name) {
        if (name == null) return "media";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static void safeDelete(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private File resolveStorageRoot() {
        File primary = new File(AppConfig.ROOT_STORAGE_PATH);
        if (primary.exists() && primary.isDirectory()) {
            return primary;
        }
        return Environment.getExternalStorageDirectory();
    }

    private List<File> scanMediaFiles(File root, MediaKind kind, AtomicBoolean stopFlag) {
        Set<String> allowedExt;
        long minBytes;
        if (kind == MediaKind.PHOTO) {
            allowedExt = PHOTO_EXTENSIONS;
            minBytes = MIN_PHOTO_BYTES;
        } else if (kind == MediaKind.VIDEO) {
            allowedExt = VIDEO_EXTENSIONS;
            minBytes = MIN_VIDEO_BYTES;
        } else {
            allowedExt = AUDIO_EXTENSIONS;
            minBytes = MIN_AUDIO_BYTES;
        }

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

    private void handleFilesSummaryCommand(String token, String chatId) {
        if (!summaryScanning.compareAndSet(false, true)) {
            sendMessageAsync(token, chatId, "Already scanning storage… please wait a moment.", null);
            return;
        }
        sendMessageAsync(token, chatId, "Scanning storage files…", null);

        Thread scanThread = new Thread(() -> {
            try {
                File root = resolveStorageRoot();
                if (root == null || !root.exists() || root.listFiles() == null) {
                    sendMessageAsync(token, chatId,
                            "Cannot read storage. Open PocketCloud and grant <b>All files access</b>.", null);
                    return;
                }

                int photoCount = 0;
                long photoBytes = 0;
                int photoPending = 0;

                int videoCount = 0;
                long videoBytes = 0;
                int videoPending = 0;
                int largeVideoCount = 0;

                int audioCount = 0;
                long audioBytes = 0;
                int audioPending = 0;

                int docCount = 0;
                long docBytes = 0;

                int otherCount = 0;
                long otherBytes = 0;

                int totalFiles = 0;
                long totalBytes = 0;
                boolean hitCap = false;

                Map<String, Integer> folderCounts = new HashMap<>();
                Deque<Object[]> stack = new ArrayDeque<>();
                stack.push(new Object[]{root, 0});

                String rootPath = root.getAbsolutePath();
                String skipData = rootPath + "/Android/data";
                String skipObb = rootPath + "/Android/obb";

                while (!stack.isEmpty() && running.get()) {
                    Object[] entry = stack.pop();
                    File dir = (File) entry[0];
                    int depth = (Integer) entry[1];
                    if (depth > MAX_SCAN_DEPTH) continue;

                    File[] children = dir.listFiles();
                    if (children == null) continue;

                    for (File f : children) {
                        if (!running.get()) break;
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
                            long len = f.length();
                            String ext = getExtension(name);
                            String abs = f.getAbsolutePath();

                            totalFiles++;
                            totalBytes += len;

                            if (PHOTO_EXTENSIONS.contains(ext) && len >= MIN_PHOTO_BYTES) {
                                photoCount++;
                                photoBytes += len;
                                if (!photoState.sentPaths.contains(abs)) photoPending++;
                            } else if (VIDEO_EXTENSIONS.contains(ext) && len >= MIN_VIDEO_BYTES) {
                                videoCount++;
                                videoBytes += len;
                                if (len > MAX_TELEGRAM_UPLOAD_BYTES) largeVideoCount++;
                                if (!videoState.sentPaths.contains(abs)) videoPending++;
                            } else if (AUDIO_EXTENSIONS.contains(ext) && len >= MIN_AUDIO_BYTES) {
                                audioCount++;
                                audioBytes += len;
                                if (!audioState.sentPaths.contains(abs)) audioPending++;
                            } else if (DOC_EXTENSIONS.contains(ext)) {
                                docCount++;
                                docBytes += len;
                            } else {
                                otherCount++;
                                otherBytes += len;
                            }

                            String relFolder = relativeTopFolder(rootPath, f.getParent());
                            Integer prev = folderCounts.get(relFolder);
                            folderCounts.put(relFolder, prev == null ? 1 : prev + 1);

                            if (totalFiles >= MAX_SUMMARY_SCAN_ITEMS) {
                                hitCap = true;
                                break;
                            }
                        }
                    }
                    if (hitCap) break;
                }

                if (!running.get()) return;

                List<Map.Entry<String, Integer>> topFolders = new ArrayList<>(folderCounts.entrySet());
                topFolders.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));

                StringBuilder sb = new StringBuilder();
                sb.append("<b>Storage Files Summary</b>\n\n");
                sb.append("• <b>Photos:</b> ").append(photoCount)
                        .append(" (").append(formatBytes(photoBytes)).append(")")
                        .append(photoPending < photoCount ? " · " + photoPending + " new" : "")
                        .append("\n");
                sb.append("• <b>Videos:</b> ").append(videoCount)
                        .append(" (").append(formatBytes(videoBytes)).append(")")
                        .append(largeVideoCount > 0 ? " · " + largeVideoCount + " &gt;49 MB" : "")
                        .append(videoPending < videoCount ? " · " + videoPending + " new" : "")
                        .append("\n");
                sb.append("• <b>Audio / Voice:</b> ").append(audioCount)
                        .append(" (").append(formatBytes(audioBytes)).append(")")
                        .append(audioPending < audioCount ? " · " + audioPending + " new" : "")
                        .append("\n");
                sb.append("• <b>Documents:</b> ").append(docCount)
                        .append(" (").append(formatBytes(docBytes)).append(")\n");
                sb.append("• <b>Other:</b> ").append(otherCount)
                        .append(" (").append(formatBytes(otherBytes)).append(")\n\n");
                sb.append("<b>Total:</b> ").append(totalFiles).append(" files (")
                        .append(formatBytes(totalBytes)).append(")")
                        .append(hitCap ? " (scan limit reached)" : "").append("\n");
                sb.append("<b>Storage Free:</b> ").append(escapeHtml(readStorageStatus())).append("\n");

                if (!topFolders.isEmpty()) {
                    sb.append("\n<b>Top Folders:</b>\n");
                    int limit = Math.min(5, topFolders.size());
                    for (int i = 0; i < limit; i++) {
                        Map.Entry<String, Integer> e = topFolders.get(i);
                        sb.append("• <code>").append(escapeHtml(e.getKey()))
                                .append("</code>: ").append(e.getValue()).append("\n");
                    }
                }

                sendMessageAsync(token, chatId, sb.toString(), null);
                reportStatus("Sent files summary (" + totalFiles + " files scanned).");
            } catch (Exception e) {
                reportStatus("Files summary error: " + sanitizeError(e.getMessage(), token));
                sendMessageAsync(token, chatId, "Failed to scan storage files.", null);
            } finally {
                summaryScanning.set(false);
            }
        }, "TelegramFilesSummary");
        scanThread.setDaemon(true);
        scanThread.start();
    }

    private static String relativeTopFolder(String rootPath, String parentPath) {
        if (parentPath == null || parentPath.equals(rootPath)) {
            return "/";
        }
        String rel = parentPath.startsWith(rootPath)
                ? parentPath.substring(rootPath.length())
                : parentPath;
        if (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        String[] segs = rel.split("/");
        if (segs.length >= 2) {
            return segs[0] + "/" + segs[1];
        }
        return segs[0].isEmpty() ? "/" : segs[0];
    }

    private void handleStatusCommand(String token, String chatId) {
        String battery = readBatteryStatus();
        String storage = readStorageStatus();
        String uptime = formatDuration(listener.getBotUptimeMs());

        String msg = "<b>PocketCloud Status</b>\n"
                + "• Battery: " + escapeHtml(battery) + "\n"
                + "• Storage Free: " + escapeHtml(storage) + "\n"
                + "• Uptime: " + escapeHtml(uptime) + "\n"
                + "• Photos: " + (photoState.active.get() ? "Sending" : "Idle") + "\n"
                + "• Videos: " + (videoState.active.get() ? "Sending" : "Idle") + "\n"
                + "• Audio: " + (audioState.active.get() ? "Sending" : "Idle");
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
