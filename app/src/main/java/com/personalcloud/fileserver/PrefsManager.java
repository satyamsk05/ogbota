package com.personalcloud.fileserver;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class PrefsManager {

    private static final String PREFS_NAME = "pocket_cloud_prefs";
    private static final String KEY_BOT_TOKEN = "telegram_bot_token";
    private static final String KEY_CHAT_ID = "telegram_chat_id";
    private static final String KEY_GITHUB_REPO = "github_repo";
    private static final String KEY_GITHUB_TOKEN = "github_token";
    private static final String KEY_NGROK_AUTHTOKEN = "ngrok_authtoken";
    private static final String KEY_NGROK_DOMAIN = "ngrok_domain";
    private static final String KEY_PASSWORD_HASH = "server_password_hash";
    private static final String KEY_PASSWORD_SALT = "server_password_salt";
    private static final String KEY_USING_DEFAULT_PASSWORD = "using_default_password";

    private static final int PBKDF2_ITERATIONS = 120_000;
    private static final int KEY_LENGTH_BITS = 256;
    private static final int SALT_BYTES = 16;

    private final SharedPreferences prefs;

    public PrefsManager(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        ensureDefaultsInitialized();
    }

    private void ensureDefaultsInitialized() {
        if (!prefs.contains(KEY_PASSWORD_HASH) || !prefs.contains(KEY_PASSWORD_SALT)) {
            savePasswordInternal(AppConfig.DEFAULT_SERVER_PASSWORD, true);
        }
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

        String existingNgrok = prefs.getString(KEY_NGROK_AUTHTOKEN, "").trim();
        if ((existingNgrok.isEmpty() || existingNgrok.equals(AppConfig.PLACEHOLDER_NGROK_AUTHTOKEN))
                && !BuildConfig.DEFAULT_NGROK_AUTHTOKEN.isEmpty()) {
            editor.putString(KEY_NGROK_AUTHTOKEN, BuildConfig.DEFAULT_NGROK_AUTHTOKEN.trim());
            changed = true;
        }

        String existingDomain = prefs.getString(KEY_NGROK_DOMAIN, "").trim();
        if (existingDomain.isEmpty() && !BuildConfig.DEFAULT_NGROK_DOMAIN.isEmpty()) {
            editor.putString(KEY_NGROK_DOMAIN, BuildConfig.DEFAULT_NGROK_DOMAIN.trim());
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

    public String getNgrokAuthtoken() {
        String fallback = BuildConfig.DEFAULT_NGROK_AUTHTOKEN.isEmpty()
                ? ""
                : BuildConfig.DEFAULT_NGROK_AUTHTOKEN;
        return prefs.getString(KEY_NGROK_AUTHTOKEN, fallback);
    }

    public void setNgrokAuthtoken(String token) {
        prefs.edit().putString(KEY_NGROK_AUTHTOKEN,
                token == null ? "" : token.trim()).commit();
    }

    public String getNgrokDomain() {
        return prefs.getString(KEY_NGROK_DOMAIN, BuildConfig.DEFAULT_NGROK_DOMAIN);
    }

    public void setNgrokDomain(String domain) {
        prefs.edit().putString(KEY_NGROK_DOMAIN,
                domain == null ? "" : domain.trim()).commit();
    }

    public boolean isUsingDefaultPassword() {
        return prefs.getBoolean(KEY_USING_DEFAULT_PASSWORD, true);
    }

    public void setServerPassword(String plainPassword) {
        if (plainPassword == null || plainPassword.isEmpty()) {
            return;
        }
        savePasswordInternal(plainPassword, false);
    }

    public boolean verifyPassword(String candidate) {
        if (candidate == null || candidate.isEmpty()) {
            return false;
        }
        String storedHashB64 = prefs.getString(KEY_PASSWORD_HASH, null);
        String storedSaltB64 = prefs.getString(KEY_PASSWORD_SALT, null);
        if (storedHashB64 == null || storedSaltB64 == null) {
            return false;
        }
        try {
            byte[] salt = Base64.decode(storedSaltB64, Base64.NO_WRAP);
            byte[] expectedHash = Base64.decode(storedHashB64, Base64.NO_WRAP);
            byte[] actualHash = hashPassword(candidate, salt);
            return MessageDigest.isEqual(expectedHash, actualHash);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void savePasswordInternal(String plainPassword, boolean isDefault) {
        byte[] salt = new byte[SALT_BYTES];
        new SecureRandom().nextBytes(salt);
        byte[] hash = hashPassword(plainPassword, salt);
        prefs.edit()
                .putString(KEY_PASSWORD_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(KEY_PASSWORD_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                .putBoolean(KEY_USING_DEFAULT_PASSWORD, isDefault)
                .commit();
    }

    private static byte[] hashPassword(String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(
                    password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS);
            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return factory.generateSecret(spec).getEncoded();
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 unavailable", e);
        }
    }
}
