package com.personalcloud.fileserver;

import java.util.regex.Pattern;

public final class AppConfig {

    private AppConfig() {}

    public static final int SERVER_PORT = 8080;
    public static final String BIND_HOST = "127.0.0.1";
    public static final String ROOT_STORAGE_PATH = "/storage/emulated/0";
    public static final String CLOUDFLARED_LIB_NAME = "libcloudflared.so";
    public static final String NGROK_LIB_NAME = "libngrok.so";

    // Placeholder constants shown in Settings before user enters real credentials
    public static final String PLACEHOLDER_TELEGRAM_BOT_TOKEN = "YOUR_TELEGRAM_BOT_TOKEN";
    public static final String PLACEHOLDER_TELEGRAM_CHAT_ID = "YOUR_TELEGRAM_CHAT_ID";
    public static final String PLACEHOLDER_NGROK_AUTHTOKEN = "YOUR_NGROK_AUTHTOKEN";
    public static final String DEFAULT_SERVER_PASSWORD = "ChangeMe123!";
    public static final String PLACEHOLDER_GITHUB_REPO = "owner/repo";

    // Notification
    public static final String NOTIFICATION_CHANNEL_ID = "pocket_cloud_server_channel";
    public static final int NOTIFICATION_ID = 1001;

    // Service Actions
    public static final String ACTION_START = "com.personalcloud.fileserver.action.START";
    public static final String ACTION_STOP = "com.personalcloud.fileserver.action.STOP";
    public static final String ACTION_RESTART = "com.personalcloud.fileserver.action.RESTART";

    // Internal UI Broadcast
    public static final String ACTION_STATE_CHANGED = "com.personalcloud.fileserver.action.STATE_CHANGED";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_DIAGNOSTICS = "diagnostics";

    // Validation patterns
    private static final Pattern REPO_PATTERN =
            Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");
    private static final Pattern CHAT_ID_PATTERN =
            Pattern.compile("^-?[0-9]+$");

    public static boolean isTelegramConfigured(String token, String chatId) {
        return token != null && !token.trim().isEmpty()
                && !token.equals(PLACEHOLDER_TELEGRAM_BOT_TOKEN)
                && chatId != null && CHAT_ID_PATTERN.matcher(chatId.trim()).matches();
    }

    public static boolean isNgrokConfigured(String authtoken) {
        return authtoken != null
                && !authtoken.trim().isEmpty()
                && !authtoken.trim().equals(PLACEHOLDER_NGROK_AUTHTOKEN);
    }

    public static boolean isValidGithubRepo(String repo) {
        return repo != null
                && !repo.equals(PLACEHOLDER_GITHUB_REPO)
                && REPO_PATTERN.matcher(repo.trim()).matches();
    }
}
