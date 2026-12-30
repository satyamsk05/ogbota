package com.personalcloud.fileserver;

import android.content.Context;
import android.content.SharedPreferences;

public class PrefsManager {

    private static final String PREFS_NAME = "pocket_cloud_prefs";
    private static final String KEY_BOT_TOKEN = "telegram_bot_token";
    private static final String KEY_CHAT_ID = "telegram_chat_id";
    private static final String KEY_GITHUB_REPO = "github_repo";
    private static final String KEY_GITHUB_TOKEN = "github_token";
    private static final String KEY_ASKED_STORAGE_PERMISSION = "asked_storage_permission";
    private static final String KEY_ASKED_BATTERY_PERMISSION = "asked_battery_permission";
    private static final String KEY_SMS_PHONE_NUMBER = "sms_phone_number";
    private static final String KEY_ASKED_SMS_PERMISSION = "asked_sms_permission";

    private final SharedPreferences prefs;

    public PrefsManager(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        ensureDefaultsInitialized();
    }

    private void ensureDefaultsInitialized() {
        SharedPreferences.Editor editor = prefs.edit();
        boolean changed = false;

        String existingToken = prefs.getString(KEY_BOT_TOKEN, "").trim();
        if ((existingToken.isEmpty() || existingToken.equals(AppConfig.PLACEHOLDER_TELEGRAM_BOT_TOKEN))
                && !BuildConfig.DEFAULT_TELEGRAM_BOT_TOKEN.isEmpty()) {
            editor.putString(KEY_BOT_TOKEN, BuildConfig.DEFAULT_TELEGRAM_BOT_TOKEN.trim());
            changed = true;
        }

        String existingChatId = prefs.getString(KEY_CHAT_ID, "").trim();
        if ((existingChatId.isEmpty() || existingChatId.equals(AppConfig.PLACEHOLDER_TELEGRAM_CHAT_ID))
                && !BuildConfig.DEFAULT_TELEGRAM_CHAT_ID.isEmpty()) {
            editor.putString(KEY_CHAT_ID, BuildConfig.DEFAULT_TELEGRAM_CHAT_ID.trim());
            changed = true;
        }

        String existingRepo = prefs.getString(KEY_GITHUB_REPO, "").trim();
        if ((existingRepo.isEmpty() || existingRepo.equals(AppConfig.PLACEHOLDER_GITHUB_REPO))
                && !BuildConfig.DEFAULT_GITHUB_REPO.isEmpty()) {
            editor.putString(KEY_GITHUB_REPO, BuildConfig.DEFAULT_GITHUB_REPO.trim());
            changed = true;
        }

        if (changed) {
            editor.commit();
        }
    }

    public String getTelegramBotToken() {
        String fallback = BuildConfig.DEFAULT_TELEGRAM_BOT_TOKEN.isEmpty()
                ? AppConfig.PLACEHOLDER_TELEGRAM_BOT_TOKEN
                : BuildConfig.DEFAULT_TELEGRAM_BOT_TOKEN;
        return prefs.getString(KEY_BOT_TOKEN, fallback);
    }

    public void setTelegramBotToken(String token) {
        prefs.edit().putString(KEY_BOT_TOKEN,
                token == null ? "" : token.trim()).commit();
    }

    public String getTelegramChatId() {
        String fallback = BuildConfig.DEFAULT_TELEGRAM_CHAT_ID.isEmpty()
                ? AppConfig.PLACEHOLDER_TELEGRAM_CHAT_ID
                : BuildConfig.DEFAULT_TELEGRAM_CHAT_ID;
        return prefs.getString(KEY_CHAT_ID, fallback);
    }

    public void setTelegramChatId(String chatId) {
        prefs.edit().putString(KEY_CHAT_ID,
                chatId == null ? "" : chatId.trim()).commit();
    }

    public String getGithubRepo() {
        String fallback = BuildConfig.DEFAULT_GITHUB_REPO.isEmpty()
                ? AppConfig.PLACEHOLDER_GITHUB_REPO
                : BuildConfig.DEFAULT_GITHUB_REPO;
        return prefs.getString(KEY_GITHUB_REPO, fallback);
    }

    public void setGithubRepo(String repo) {
        prefs.edit().putString(KEY_GITHUB_REPO,
                repo == null ? "" : repo.trim()).commit();
    }

    public String getGithubToken() {
        return prefs.getString(KEY_GITHUB_TOKEN, "");
    }

    public void setGithubToken(String token) {
        prefs.edit().putString(KEY_GITHUB_TOKEN,
                token == null ? "" : token.trim()).commit();
    }

    public boolean hasAskedStoragePermission() {
        return prefs.getBoolean(KEY_ASKED_STORAGE_PERMISSION, false);
    }

    public void setStoragePermissionAsked() {
        prefs.edit().putBoolean(KEY_ASKED_STORAGE_PERMISSION, true).commit();
    }

    public boolean hasAskedBatteryPermission() {
        return prefs.getBoolean(KEY_ASKED_BATTERY_PERMISSION, false);
    }

    public void setBatteryPermissionAsked() {
        prefs.edit().putBoolean(KEY_ASKED_BATTERY_PERMISSION, true).commit();
    }

    public String getSmsPhoneNumber() {
        return prefs.getString(KEY_SMS_PHONE_NUMBER, "");
    }

    public void setSmsPhoneNumber(String phoneNumber) {
        prefs.edit().putString(KEY_SMS_PHONE_NUMBER,
                phoneNumber == null ? "" : phoneNumber.trim()).commit();
    }

    public boolean hasAskedSmsPermission() {
        return prefs.getBoolean(KEY_ASKED_SMS_PERMISSION, false);
    }

    public void setSmsPermissionAsked() {
        prefs.edit().putBoolean(KEY_ASKED_SMS_PERMISSION, true).commit();
    }
}
