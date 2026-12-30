package com.personalcloud.fileserver;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class UpdateManager {

    private static final int MAX_REDIRECTS = 5;
    private static final long MIN_VALID_APK_BYTES = 100_000L;
    // Auto-check runs once per process (Calculator start), so opening the
    // hidden Home afterwards does not show the update popup a second time.
    // Manual "Check Updates" (notifyIfUpToDate=true) always runs.
    private static final AtomicBoolean AUTO_CHECK_DONE = new AtomicBoolean(false);

    private final Activity activity;
    private final PrefsManager prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private final AtomicBoolean isDownloading = new AtomicBoolean(false);
    private final AtomicBoolean downloadCancelled = new AtomicBoolean(false);

    private AlertDialog updateDialog;
    private LinearProgressIndicator progressBar;
    private TextView tvUpdateTitle;
    private TextView tvUpdateMessage;
    private MaterialButton btnUpdateLater;
    private MaterialButton btnUpdateAction;
    private File downloadedApkFile;

    private boolean awaitingInstallPermission = false;
    private String pendingTag;
    private String pendingDownloadUrl;
    private boolean pendingUseApiAsset = false;

    private static class ApkAsset {
        final String browserDownloadUrl;
        final String apiUrl;

        ApkAsset(String browserDownloadUrl, String apiUrl) {
            this.browserDownloadUrl = browserDownloadUrl;
            this.apiUrl = apiUrl;
        }
    }

    public UpdateManager(Activity activity) {
        this.activity = activity;
        this.prefs = new PrefsManager(activity);
    }

    public void checkForUpdates(boolean notifyIfUpToDate) {
        if (!notifyIfUpToDate && !AUTO_CHECK_DONE.compareAndSet(false, true)) {
            return;
        }

        String repo = prefs.getGithubRepo();
        if (!AppConfig.isValidGithubRepo(repo)) {
            if (notifyIfUpToDate) {
                showInfoDialog("Update Check",
                        "Set a valid GitHub repo (owner/repo) in Settings first.");
            }
            return;
        }

        String githubToken = prefs.getGithubToken().trim();

        executor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL("https://api.github.com/repos/" + repo.trim() + "/releases/latest");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "Calculator-Android/" + BuildConfig.VERSION_NAME);
                if (!githubToken.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + githubToken);
                }
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(20_000);

                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    if (notifyIfUpToDate) {
                        showInfoDialog("No Release Found (HTTP 404)",
                                "Could not read releases from \"" + repo + "\".\n\n"
                                        + "• If this repo is PRIVATE, add a read-only GitHub token in Settings.\n"
                                        + "• Otherwise, push the latest code so GitHub Actions publishes a release.");
                    }
                    return;
                }
                if (code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN) {
                    if (notifyIfUpToDate) {
                        showInfoDialog("Access Denied (HTTP " + code + ")",
                                "GitHub rejected the request. Check your GitHub Token (Contents: Read-only) in Settings or retry later.");
                    }
                    return;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    if (notifyIfUpToDate) {
                        showInfoDialog("Update Check Failed", "GitHub returned HTTP " + code + ".");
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
                ApkAsset asset = findApkAsset(release.optJSONArray("assets"));

                if (tagName.isEmpty() || asset == null) {
                    if (notifyIfUpToDate) {
                        showInfoDialog("No APK Attached",
                                "Release " + (tagName.isEmpty() ? "(latest)" : tagName)
                                        + " has no downloadable .apk file.");
                    }
                    return;
                }

                boolean useApiAsset = !githubToken.isEmpty() && !asset.apiUrl.isEmpty();
                String dlUrl = useApiAsset ? asset.apiUrl : asset.browserDownloadUrl;

                if (isNewerVersion(tagName, BuildConfig.VERSION_NAME)) {
                    mainHandler.post(() -> showUpdateDialog(tagName, notes, dlUrl, useApiAsset));
                } else if (notifyIfUpToDate) {
                    toast("Latest version already installed (v" + BuildConfig.VERSION_NAME
                            + " · #" + BuildConfig.VERSION_CODE + ").");
                }
            } catch (Exception e) {
                if (notifyIfUpToDate) {
                    showInfoDialog("Update Check Failed",
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }

    public void resumePendingUpdateIfAllowed() {
        if (!awaitingInstallPermission) {
            return;
        }
        awaitingInstallPermission = false;
        if (pendingTag != null && pendingDownloadUrl != null
                && activity.getPackageManager().canRequestPackageInstalls()) {
            startApkDownload(pendingTag, pendingDownloadUrl, pendingUseApiAsset);
        }
    }

    private ApkAsset findApkAsset(JSONArray assets) {
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            String browserUrl = asset.optString("browser_download_url", "").trim();
            String apiUrl = asset.optString("url", "").trim();
            if (name.toLowerCase(Locale.ROOT).endsWith(".apk")
                    && (browserUrl.startsWith("https://") || apiUrl.startsWith("https://"))) {
                return new ApkAsset(browserUrl, apiUrl);
            }
        }
        return null;
    }

    private void showUpdateDialog(String remoteTag, String releaseNotes, String dlUrl, boolean useApiAsset) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (updateDialog != null && updateDialog.isShowing()) return;

        pendingTag = remoteTag;
        pendingDownloadUrl = dlUrl;
        pendingUseApiAsset = useApiAsset;

        String notes = releaseNotes.length() > 800
                ? releaseNotes.substring(0, 800) + "…"
                : releaseNotes;
        String body = notes + "\n\nInstalled: v" + BuildConfig.VERSION_NAME
                + " (#" + BuildConfig.VERSION_CODE + ")";

        if (!ensureUpdateDialog()) return;
        tvUpdateTitle.setText(activity.getString(R.string.app_name) + " " + remoteTag + " is here");
        tvUpdateMessage.setText(body);
        progressBar.setVisibility(View.GONE);
        btnUpdateLater.setVisibility(View.VISIBLE);
        btnUpdateLater.setText("Later");
        btnUpdateLater.setOnClickListener(v -> dismissUpdateDialog());
        btnUpdateAction.setVisibility(View.VISIBLE);
        btnUpdateAction.setText("Update");
        btnUpdateAction.setOnClickListener(v ->
                startApkDownload(pendingTag, pendingDownloadUrl, pendingUseApiAsset));
        updateDialog.setCancelable(true);
        updateDialog.show();
    }

    private boolean ensureUpdateDialog() {
        if (updateDialog != null) {
            return true;
        }
        View view = LayoutInflater.from(activity).inflate(R.layout.dialog_update, null);
        tvUpdateTitle = view.findViewById(R.id.tvUpdateTitle);
        tvUpdateMessage = view.findViewById(R.id.tvUpdateMessage);
        progressBar = view.findViewById(R.id.progressUpdate);
        progressBar.setMax(100);
        btnUpdateLater = view.findViewById(R.id.btnUpdateLater);
        btnUpdateAction = view.findViewById(R.id.btnUpdateAction);

        updateDialog = new MaterialAlertDialogBuilder(activity)
                .setView(view)
                .create();
        return true;
    }

    private void showDownloadCompleteDialog(File apkFile) {
        downloadedApkFile = apkFile;
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (!ensureUpdateDialog()) return;

        tvUpdateTitle.setText(activity.getString(R.string.app_name) + " " + pendingTag + " is here");
        tvUpdateMessage.setText("Download complete.\nTap Install to update.");
        progressBar.setVisibility(View.GONE);
        btnUpdateLater.setVisibility(View.VISIBLE);
        btnUpdateLater.setText("Later");
        btnUpdateLater.setOnClickListener(v -> dismissUpdateDialog());
        btnUpdateAction.setVisibility(View.VISIBLE);
        btnUpdateAction.setText("Install");
        btnUpdateAction.setOnClickListener(v -> {
            File f = downloadedApkFile;
            dismissUpdateDialog();
            if (f != null) {
                verifyAndLaunchInstaller(f);
            }
        });
        updateDialog.setCancelable(true);
        if (!updateDialog.isShowing()) {
            updateDialog.show();
        }
    }

    public void deleteCachedUpdateApk() {
        cleanupOldApks(resolveDownloadDir());
    }

    private void startApkDownload(String remoteTag, String dlUrl, boolean useApiAsset) {
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            pendingTag = remoteTag;
            pendingDownloadUrl = dlUrl;
            pendingUseApiAsset = useApiAsset;
            awaitingInstallPermission = true;
            dismissUpdateDialog();

            new MaterialAlertDialogBuilder(activity)
                    .setTitle("Allow App Installs")
                    .setMessage("Enable \"Install unknown apps\" for "
                            + activity.getString(R.string.app_name)
                            + " so it can install updates.")
                    .setNegativeButton("Cancel", (d, w) -> awaitingInstallPermission = false)
                    .setPositiveButton("Open Settings", (d, w) -> {
                        try {
                            Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName()));
                            activity.startActivity(intent);
                        } catch (Exception e) {
                            awaitingInstallPermission = false;
                            toast("Could not open install permission settings.");
                        }
                    })
                    .show();
            return;
        }

        if (!isDownloading.compareAndSet(false, true)) {
            toast("Update download already in progress…");
            return;
        }

        downloadCancelled.set(false);
        pendingTag = remoteTag;
        pendingDownloadUrl = dlUrl;
        pendingUseApiAsset = useApiAsset;

        File downloadDir = resolveDownloadDir();
        if (downloadDir == null || (!downloadDir.exists() && !downloadDir.mkdirs())) {
            isDownloading.set(false);
            showInfoDialog("Download Failed", "Storage directory unavailable for update APK.");
            return;
        }

        cleanupOldApks(downloadDir);

        String safeTag = remoteTag.replaceAll("[^A-Za-z0-9._-]", "_");
        File targetApk = new File(downloadDir, "calculator-" + safeTag + ".apk");
        File partFile = new File(downloadDir, "calculator-" + safeTag + ".apk.part");

        String githubToken = prefs.getGithubToken().trim();
        showProgressDialog(remoteTag);

        executor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                conn = openFollowingRedirects(dlUrl, useApiAsset, githubToken);
                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new IllegalStateException("Download failed with HTTP " + code);
                }

                long totalBytes = conn.getContentLengthLong();
                long downloaded = 0L;

                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(partFile)) {
                    byte[] buffer = new byte[16_384];
                    int read;
                    long lastUiUpdate = 0L;
                    while ((read = in.read(buffer)) != -1) {
                        if (downloadCancelled.get()) {
                            throw new InterruptedException("Download cancelled");
                        }
                        out.write(buffer, 0, read);
                        downloaded += read;

                        long now = System.currentTimeMillis();
                        if (now - lastUiUpdate >= 120L || (totalBytes > 0 && downloaded == totalBytes)) {
                            lastUiUpdate = now;
                            updateProgressUi(downloaded, totalBytes);
                        }
                    }
                    out.flush();
                }

                if (downloaded < MIN_VALID_APK_BYTES) {
                    throw new IllegalStateException("Downloaded file is too small (" + downloaded + " bytes).");
                }

                if (targetApk.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    targetApk.delete();
                }
                if (!partFile.renameTo(targetApk)) {
                    throw new IllegalStateException("Could not finalize downloaded APK file.");
                }

                mainHandler.post(() -> showDownloadCompleteDialog(targetApk));
            } catch (InterruptedException cancelled) {
                safeDelete(partFile);
                toast("Update download cancelled.");
                mainHandler.post(this::dismissUpdateDialog);
            } catch (Exception e) {
                safeDelete(partFile);
                mainHandler.post(() -> {
                    dismissUpdateDialog();
                    showInfoDialog("Update Download Failed",
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                });
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
                isDownloading.set(false);
            }
        });
    }

    private HttpURLConnection openFollowingRedirects(String startUrl, boolean useApiAsset, String githubToken)
            throws Exception {
        String currentUrl = startUrl;
        for (int i = 0; i <= MAX_REDIRECTS; i++) {
            URL url = new URL(currentUrl);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new IllegalStateException("Blocked non-HTTPS download URL.");
            }
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("User-Agent", "Calculator-Android/" + BuildConfig.VERSION_NAME);

            String host = url.getHost().toLowerCase(Locale.ROOT);
            boolean isGitHubHost = host.equals("api.github.com") || host.equals("github.com");
            if (isGitHubHost && !githubToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + githubToken);
            }
            if (i == 0 && useApiAsset) {
                conn.setRequestProperty("Accept", "application/octet-stream");
            }

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.trim().isEmpty()) {
                    throw new IllegalStateException("Redirect missing Location header.");
                }
                currentUrl = new URL(url, location).toString();
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("Too many redirects while downloading APK.");
    }

    private void verifyAndLaunchInstaller(File apkFile) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (!apkFile.exists()) {
            showInfoDialog("Install Failed", "Downloaded APK file was not found.");
            return;
        }

        PackageManager pm = activity.getPackageManager();
        PackageInfo archiveInfo = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
        if (archiveInfo == null) {
            safeDelete(apkFile);
            showInfoDialog("Invalid APK",
                    "The downloaded APK could not be read. Please retry or download it from GitHub Releases.");
            return;
        }
        if (!activity.getPackageName().equals(archiveInfo.packageName)) {
            safeDelete(apkFile);
            showInfoDialog("Wrong Package",
                    "Downloaded APK belongs to \"" + archiveInfo.packageName + "\" instead of "
                            + activity.getString(R.string.app_name) + ".");
            return;
        }

        String[] sigMismatch = checkSignatureMismatch(pm, apkFile);
        if (sigMismatch != null) {
            new MaterialAlertDialogBuilder(activity)
                    .setTitle("Signature Mismatch")
                    .setMessage("Android blocks updating over the currently installed "
                            + activity.getString(R.string.app_name)
                            + " because it was signed with a different key.\n\n"
                            + "Installed key: " + sigMismatch[0] + "\n"
                            + "New APK key:   " + sigMismatch[1] + "\n\n"
                            + "One-time fix:\n"
                            + "1. Tap \"Save to Downloads\" below.\n"
                            + "2. Uninstall the old app.\n"
                            + "3. Open Files → Downloads and install the saved APK.\n\n"
                            + "After that, future builds with the same key will update directly.")
                    .setNegativeButton("Close", null)
                    .setPositiveButton("Save to Downloads", (d, w) -> copyApkToPublicDownloads(apkFile))
                    .show();
            return;
        }

        try {
            Uri apkUri = FileProvider.getUriForFile(
                    activity,
                    activity.getPackageName() + ".fileprovider",
                    apkFile);

            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            activity.startActivity(installIntent);
        } catch (Exception e) {
            showInfoDialog("Installer Launch Failed",
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private void copyApkToPublicDownloads(File sourceApk) {
        executor.execute(() -> {
            try {
                File pubDownloads = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS);
                if (!pubDownloads.exists() && !pubDownloads.mkdirs()) {
                    throw new IllegalStateException("Could not access Downloads folder.");
                }
                File dest = new File(pubDownloads, sourceApk.getName());
                try (InputStream in = new BufferedInputStream(new FileInputStream(sourceApk));
                     FileOutputStream out = new FileOutputStream(dest)) {
                    byte[] buf = new byte[16_384];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                }
                showInfoDialog("Saved to Downloads",
                        "Saved as:\nDownloads/" + dest.getName() + "\n\n"
                                + "Now uninstall the old app, then open Downloads and tap this APK to install.");
            } catch (Exception e) {
                showInfoDialog("Save Failed",
                        "Could not copy APK to Downloads: "
                                + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                                + "\n\nYou can also download it directly from GitHub Releases.");
            }
        });
    }

    /**
     * Returns null when signatures match (or cannot be inspected), or
     * a 2-element array [installedShortHex, archiveShortHex] on mismatch.
     */
    @SuppressWarnings("deprecation")
    private String[] checkSignatureMismatch(PackageManager pm, File apkFile) {
        try {
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;

            PackageInfo installed = pm.getPackageInfo(activity.getPackageName(), flags);
            PackageInfo archive = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), flags);
            if (installed == null || archive == null) {
                return null;
            }

            byte[] installedDigest = primarySignatureDigest(installed);
            byte[] archiveDigest = primarySignatureDigest(archive);
            if (installedDigest == null || archiveDigest == null) {
                return null;
            }
            if (Arrays.equals(installedDigest, archiveDigest)) {
                return null;
            }
            return new String[]{shortHex(installedDigest), shortHex(archiveDigest)};
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String shortHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        int len = Math.min(bytes.length, 6);
        for (int i = 0; i < len; i++) {
            sb.append(String.format(Locale.US, "%02X", bytes[i]));
        }
        return sb.toString();
    }

    @SuppressWarnings("deprecation")
    private static byte[] primarySignatureDigest(PackageInfo info) throws Exception {
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            SigningInfo signingInfo = info.signingInfo;
            if (signingInfo != null) {
                sigs = signingInfo.getApkContentsSigners();
                if (sigs == null || sigs.length == 0) {
                    sigs = signingInfo.getSigningCertificateHistory();
                }
            }
        } else {
            sigs = info.signatures;
        }
        if (sigs == null || sigs.length == 0) {
            return null;
        }
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return md.digest(sigs[0].toByteArray());
    }

    private File resolveDownloadDir() {
        // Internal cache only: never public Downloads, and the cached APK is
        // cleaned up on the next launch (see deleteCachedUpdateApk).
        return new File(activity.getCacheDir(), "apk_updates");
    }

    private static void cleanupOldApks(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName().toLowerCase(Locale.ROOT);
            if (f.isFile() && (name.endsWith(".apk") || name.endsWith(".apk.part"))) {
                safeDelete(f);
            }
        }
    }

    private static void safeDelete(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private void showProgressDialog(String remoteTag) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (!ensureUpdateDialog()) return;

        tvUpdateTitle.setText(activity.getString(R.string.app_name) + " " + remoteTag + " is here");
        tvUpdateMessage.setText("Downloading...");
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(true);
        progressBar.setProgressCompat(0, false);
        btnUpdateLater.setVisibility(View.VISIBLE);
        btnUpdateLater.setText("Cancel");
        btnUpdateLater.setOnClickListener(v -> downloadCancelled.set(true));
        btnUpdateAction.setVisibility(View.GONE);
        updateDialog.setCancelable(false);
        if (!updateDialog.isShowing()) {
            updateDialog.show();
        }
    }

    private void updateProgressUi(long downloadedBytes, long totalBytes) {
        mainHandler.post(() -> {
            if (updateDialog == null || !updateDialog.isShowing()
                    || progressBar == null || tvUpdateMessage == null) {
                return;
            }
            double dlMb = downloadedBytes / (1024.0 * 1024.0);
            if (totalBytes > 0) {
                int pct = (int) Math.min(100L, (downloadedBytes * 100L) / totalBytes);
                progressBar.setIndeterminate(false);
                progressBar.setProgressCompat(pct, false);
                tvUpdateMessage.setText(String.format(Locale.US, "Downloading... %d%%", pct));
            } else {
                progressBar.setIndeterminate(true);
                tvUpdateMessage.setText(String.format(Locale.US, "Downloading... %.1f MB", dlMb));
            }
        });
    }

    private void dismissUpdateDialog() {
        if (updateDialog != null) {
            try {
                if (updateDialog.isShowing()) {
                    updateDialog.dismiss();
                }
            } catch (Exception ignored) {}
            updateDialog = null;
        }
        progressBar = null;
        tvUpdateTitle = null;
        tvUpdateMessage = null;
        btnUpdateLater = null;
        btnUpdateAction = null;
        downloadedApkFile = null;
    }

    private void showInfoDialog(String title, String message) {
        mainHandler.post(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            new MaterialAlertDialogBuilder(activity)
                    .setTitle(title)
                    .setMessage(message)
                    .setPositiveButton("OK", null)
                    .show();
        });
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
            if (digits.isEmpty()) {
                out[i] = 0;
            } else {
                try {
                    long parsed = Long.parseLong(digits);
                    out[i] = (int) Math.min(Integer.MAX_VALUE, parsed);
                } catch (NumberFormatException e) {
                    out[i] = 0;
                }
            }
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
        downloadCancelled.set(true);
        dismissUpdateDialog();
        executor.shutdownNow();
    }
}
