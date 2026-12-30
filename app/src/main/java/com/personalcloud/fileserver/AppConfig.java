package com.personalcloud.fileserver;

import java.util.regex.Pattern;

public final class AppConfig {

    private AppConfig() {}

    public static final String ROOT_STORAGE_PATH = "/storage/emulated/0";

    // Placeholder constants shown before credentials are configured
    public static final String PLACEHOLDER_TELEGRAM_BOT_TOKEN = "YOUR_TELEGRAM_BOT_TOKEN";
    public static final String PLACEHOLDER_TELEGRAM_CHAT_ID = "YOUR_TELEGRAM_CHAT_ID";
    public static final String PLACEHOLDER_GITHUB_REPO = "owner/repo";

    // Notification
    public static final String NOTIFICATION_CHANNEL_ID = "calculator_bot_channel_v2";
    public static final int NOTIFICATION_ID = 1001;

    // Service Actions
    public static final String ACTION_START = "com.personalcloud.fileserver.action.START";
    public static final String ACTION_STOP = "com.personalcloud.fileserver.action.STOP";
    public static final String ACTION_RESTART = "com.personalcloud.fileserver.action.RESTART";

    // Internal UI Broadcast
    public static final String ACTION_STATE_CHANGED = "com.personalcloud.fileserver.action.STATE_CHANGED";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_DIAGNOSTICS = "diagnostics";
    public static final String EXTRA_OPEN_SETTINGS = "open_settings";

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

    public static boolean isValidGithubRepo(String repo) {
        return repo != null
                && !repo.equals(PLACEHOLDER_GITHUB_REPO)
                && REPO_PATTERN.matcher(repo.trim()).matches();
    }
}
