package com.personalcloud.fileserver;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class UpdateManager {

    private final Activity activity;
    private final PrefsManager prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private long activeDownloadId = -1L;
    private File pendingApkFile;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver downloadReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);
            if (id == activeDownloadId && id != -1L) {
                verifyAndInstallDownload(id);
            }
        }
    };

    public UpdateManager(Activity activity) {
        this.activity = activity;
        this.prefs = new PrefsManager(activity);
    }

    public void checkForUpdates(boolean notifyIfUpToDate) {
        String repo = prefs.getGithubRepo();
        if (!AppConfig.isValidGithubRepo(repo)) {
            if (notifyIfUpToDate) {
                toast("Set a valid GitHub repo (owner/repo) in Settings first.");
            }
            return;
        }

        executor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL("https://api.github.com/repos/" + repo.trim() + "/releases/latest");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "PocketCloud-Android/" + BuildConfig.VERSION_NAME);
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(15_000);

                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    if (notifyIfUpToDate) {
                        toast("No release found (HTTP " + code + ").");
                    }
                    return;
                }

                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }

                JSONObject release = new JSONObject(sb.toString());
                String tagName = release.optString("tag_name", "").trim();
                String notes = release.optString("body", "Bug fixes and improvements.").trim();
                String apkUrl = findApkAssetUrl(release.optJSONArray("assets"));

                if (tagName.isEmpty() || apkUrl == null) {
                    if (notifyIfUpToDate) {
                        toast("Latest release has no downloadable APK asset.");
                    }
                    return;
                }

                if (isNewerVersion(tagName, BuildConfig.VERSION_NAME)) {
                    mainHandler.post(() -> showUpdateDialog(tagName, notes, apkUrl));
                } else if (notifyIfUpToDate) {
                    toast("You are on the latest version (v" + BuildConfig.VERSION_NAME + ").");
                }
            } catch (Exception e) {
                if (notifyIfUpToDate) {
                    toast("Update check failed: " + e.getMessage());
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }

    private String findApkAssetUrl(JSONArray assets) {
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            String dlUrl = asset.optString("browser_download_url", "");
            if (name.toLowerCase().endsWith(".apk") && dlUrl.startsWith("https://")) {
                return dlUrl;
            }
        }
        return null;
    }

    private void showUpdateDialog(String remoteTag, String releaseNotes, String apkUrl) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        String body = "Version " + remoteTag + " is available (installed: v"
                + BuildConfig.VERSION_NAME + ").\n\n" + releaseNotes;

        new MaterialAlertDialogBuilder(activity)
                .setTitle("Update Available")
                .setMessage(body)
                .setNegativeButton("Later", null)
                .setPositiveButton("Update Now", (d, w) -> startApkDownload(remoteTag, apkUrl))
                .show();
    }

    private void startApkDownload(String remoteTag, String apkUrl) {
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            new MaterialAlertDialogBuilder(activity)
                    .setTitle("Allow App Installs")
                    .setMessage("Enable \"Install unknown apps\" for PocketCloud to install updates.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Open Settings", (d, w) -> {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(intent);
                    })
                    .show();
            return;
        }

        ensureReceiverRegistered();

        String safeTag = remoteTag.replaceAll("[^A-Za-z0-9._-]", "_");
        String fileName = "PocketCloud-" + safeTag + ".apk";
        File dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) {
            toast("Storage unavailable for update download.");
            return;
        }
        pendingApkFile = new File(dir, fileName);
        if (pendingApkFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            pendingApkFile.delete();
        }

        DownloadManager dm = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) {
            toast("DownloadManager unavailable.");
            return;
        }

        DownloadManager.Request req = new DownloadManager.Request(Uri.parse(apkUrl))
                .setTitle("PocketCloud " + remoteTag)
                .setDescription("Downloading update APK…")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, fileName);

        activeDownloadId = dm.enqueue(req);
        toast("Downloading PocketCloud " + remoteTag + "…");
    }

    private void verifyAndInstallDownload(long downloadId) {
        DownloadManager dm = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) return;

        DownloadManager.Query query = new DownloadManager.Query().setFilterById(downloadId);
        try (Cursor cursor = dm.query(query)) {
            if (cursor != null && cursor.moveToFirst()) {
                int statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS);
                if (statusIdx >= 0 && cursor.getInt(statusIdx) == DownloadManager.STATUS_SUCCESSFUL) {
                    launchInstaller();
                } else {
                    toast("Update download failed.");
                }
            }
        }
    }

    private void launchInstaller() {
        if (pendingApkFile == null || !pendingApkFile.exists()) {
            toast("Downloaded APK not found.");
            return;
        }
        Uri apkUri = FileProvider.getUriForFile(
                activity,
                activity.getPackageName() + ".fileprovider",
                pendingApkFile);

        Intent installIntent = new Intent(Intent.ACTION_VIEW);
        installIntent.setDataAndType(apkUri, "application/vnd.android.package-archive");
        installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        activity.startActivity(installIntent);
    }

    private void ensureReceiverRegistered() {
        if (receiverRegistered) return;
        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        ContextCompat.registerReceiver(activity, downloadReceiver, filter,
                ContextCompat.RECEIVER_EXPORTED);
        receiverRegistered = true;
    }

    public static boolean isNewerVersion(String remoteTag, String currentVersion) {
        int[] remote = parseVersionParts(remoteTag);
        int[] local = parseVersionParts(currentVersion);
        int maxLen = Math.max(remote.length, local.length);
        for (int i = 0; i < maxLen; i++) {
            int r = i < remote.length ? remote[i] : 0;
            int l = i < local.length ? local[i] : 0;
            if (r > l) return true;
            if (r < l) return false;
        }
        return false;
    }

    private static int[] parseVersionParts(String version) {
        if (version == null) return new int[]{0};
        String cleaned = version.trim().replaceFirst("^[vV]", "");
        int dashIdx = cleaned.indexOf('-');
        if (dashIdx >= 0) cleaned = cleaned.substring(0, dashIdx);
        String[] raw = cleaned.split("\\.");
        int[] out = new int[raw.length];
        for (int i = 0; i < raw.length; i++) {
            String digits = raw[i].replaceAll("[^0-9]", "");
            out[i] = digits.isEmpty() ? 0 : Integer.parseInt(digits);
        }
        return out;
    }

    private void toast(String msg) {
        mainHandler.post(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) {
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    public void destroy() {
        if (receiverRegistered) {
            try {
                activity.unregisterReceiver(downloadReceiver);
            } catch (IllegalArgumentException ignored) {}
            receiverRegistered = false;
        }
        executor.shutdownNow();
    }
}
