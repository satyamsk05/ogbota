package com.personalcloud.fileserver;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;

public class MainActivity extends AppCompatActivity {

    private PrefsManager prefs;
    private UpdateManager updateManager;

    private TextView tvVersion;
    private LinearLayout badgeStatus;
    private View dotStatus;
    private TextView tvStatusBadge;
    private TextView tvStatusDetail;
    private MaterialButton btnToggleBot;
    private TextView tvStorageStatus;
    private MaterialButton btnStoragePerm;
    private TextView tvBatteryStatus;
    private MaterialButton btnBatteryOpt;
    private TextView tvTelegramSummary;
    private TextView tvRepoSummary;
    private TextView tvDiagnostics;

    private boolean stateReceiverRegistered = false;
    private boolean askedStorageOnLaunch = false;
    private boolean askedBatteryOnLaunch = false;
    private boolean askedNotifOnLaunch = false;
    private boolean launchPromptInFlight = false;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String stateName = intent.getStringExtra(AppConfig.EXTRA_STATE);
            String message = intent.getStringExtra(AppConfig.EXTRA_MESSAGE);
            String diag = intent.getStringExtra(AppConfig.EXTRA_DIAGNOSTICS);
            CloudServerService.BotState state = CloudServerService.BotState.OFFLINE;
            if (stateName != null) {
                try {
                    state = CloudServerService.BotState.valueOf(stateName);
                } catch (IllegalArgumentException ignored) {}
            }
            renderBotState(state, message);
            if (diag != null && tvDiagnostics != null) {
                tvDiagnostics.setText(diag);
            }
        }
    };

    private final ActivityResultLauncher<String[]> legacyPermissionsLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(),
                    result -> {
                        launchPromptInFlight = false;
                        updatePermissionStatuses();
                        promptNextMissingPermissionOnLaunch();
                    });

    private final ActivityResultLauncher<String> notificationPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(),
                    granted -> {
                        launchPromptInFlight = false;
                        if (CloudServerService.getCurrentState() != CloudServerService.BotState.ONLINE
                                && hasAllFilesAccess()
                                && AppConfig.isTelegramConfigured(prefs.getTelegramBotToken(), prefs.getTelegramChatId())) {
                            startBotService();
                        }
                    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        if (savedInstanceState != null) {
            askedStorageOnLaunch = savedInstanceState.getBoolean("asked_storage", false);
            askedBatteryOnLaunch = savedInstanceState.getBoolean("asked_battery", false);
            askedNotifOnLaunch = savedInstanceState.getBoolean("asked_notif", false);
        }

        prefs = new PrefsManager(this);
        updateManager = new UpdateManager(this);

        bindViews();
        wireActions();
        refreshConfigSummary();
        updatePermissionStatuses();
        renderBotState(
                CloudServerService.getCurrentState(),
                CloudServerService.getLastStatusMessage());

        updateManager.checkForUpdates(false);
        getWindow().getDecorView().post(this::promptNextMissingPermissionOnLaunch);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putBoolean("asked_storage", askedStorageOnLaunch);
        outState.putBoolean("asked_battery", askedBatteryOnLaunch);
        outState.putBoolean("asked_notif", askedNotifOnLaunch);
        super.onSaveInstanceState(outState);
    }

    private void bindViews() {
        tvVersion = findViewById(R.id.tvVersion);
        badgeStatus = findViewById(R.id.badgeStatus);
        dotStatus = findViewById(R.id.dotStatus);
        tvStatusBadge = findViewById(R.id.tvStatusBadge);
        tvStatusDetail = findViewById(R.id.tvStatusDetail);
        btnToggleBot = findViewById(R.id.btnToggleBot);
        tvStorageStatus = findViewById(R.id.tvStorageStatus);
        btnStoragePerm = findViewById(R.id.btnStoragePerm);
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus);
        btnBatteryOpt = findViewById(R.id.btnBatteryOpt);
        tvTelegramSummary = findViewById(R.id.tvTelegramSummary);
        tvRepoSummary = findViewById(R.id.tvRepoSummary);
        tvDiagnostics = findViewById(R.id.tvDiagnostics);

        tvVersion.setText("Telegram Media Bot · v" + BuildConfig.VERSION_NAME
                + " (#" + BuildConfig.VERSION_CODE + ")");
        tvDiagnostics.setText(CloudServerService.getDiagnosticsText());
    }

    private void wireActions() {
        View.OnClickListener openSettings = v -> showSettingsDialog();
        findViewById(R.id.btnSettings).setOnClickListener(openSettings);
        findViewById(R.id.btnOpenSettings).setOnClickListener(openSettings);
        findViewById(R.id.btnTestTelegram).setOnClickListener(v -> runTelegramTest());
        findViewById(R.id.btnCopyLog).setOnClickListener(v -> copyDiagnosticsLog());

        findViewById(R.id.btnCheckUpdates).setOnClickListener(v -> {
            Toast.makeText(this, "Checking GitHub Releases…", Toast.LENGTH_SHORT).show();
            updateManager.checkForUpdates(true);
        });

        btnToggleBot.setOnClickListener(v -> handleToggleBot());
        btnStoragePerm.setOnClickListener(v -> requestStorageAccess());
        btnBatteryOpt.setOnClickListener(v -> requestBatteryExemption());
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!stateReceiverRegistered) {
            IntentFilter filter = new IntentFilter(AppConfig.ACTION_STATE_CHANGED);
            ContextCompat.registerReceiver(this, stateReceiver, filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED);
            stateReceiverRegistered = true;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionStatuses();
        refreshConfigSummary();
        renderBotState(
                CloudServerService.getCurrentState(),
                CloudServerService.getLastStatusMessage());
        if (tvDiagnostics != null) {
            tvDiagnostics.setText(CloudServerService.getDiagnosticsText());
        }
        if (updateManager != null) {
            updateManager.resumePendingUpdateIfAllowed();
        }
        if (launchPromptInFlight) {
            launchPromptInFlight = false;
            getWindow().getDecorView().post(this::promptNextMissingPermissionOnLaunch);
        }
    }

    private void promptNextMissingPermissionOnLaunch() {
        if (isFinishing() || isDestroyed() || launchPromptInFlight) {
            return;
        }
        if (!hasAllFilesAccess() && !askedStorageOnLaunch) {
            askedStorageOnLaunch = true;
            launchPromptInFlight = true;
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Allow Storage Access")
                    .setMessage("Grant \"All files access\" so PocketCloud can send your photos, videos, and audio on Telegram.")
                    .setCancelable(false)
                    .setNegativeButton("Later", (d, w) -> {
                        launchPromptInFlight = false;
                        promptNextMissingPermissionOnLaunch();
                    })
                    .setPositiveButton("Allow", (d, w) -> requestStorageAccess())
                    .show();
            return;
        }
        if (!isBatteryOptimizationExempt() && !askedBatteryOnLaunch) {
            askedBatteryOnLaunch = true;
            launchPromptInFlight = true;
            requestBatteryExemption();
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
                && !askedNotifOnLaunch) {
            askedNotifOnLaunch = true;
            launchPromptInFlight = true;
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
        }
    }

    @Override
    protected void onStop() {
        if (stateReceiverRegistered) {
            try {
                unregisterReceiver(stateReceiver);
            } catch (IllegalArgumentException ignored) {}
            stateReceiverRegistered = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (updateManager != null) {
            updateManager.destroy();
        }
        super.onDestroy();
    }

    private void handleToggleBot() {
        if (CloudServerService.getCurrentState() == CloudServerService.BotState.ONLINE) {
            Intent stopIntent = new Intent(this, CloudServerService.class);
            stopIntent.setAction(AppConfig.ACTION_STOP);
            startService(stopIntent);
            return;
        }

        if (!hasAllFilesAccess()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Storage Access Needed")
                    .setMessage("Grant \"All files access\" so PocketCloud can send your photos and videos on Telegram.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Grant Access", (d, w) -> requestStorageAccess())
                    .show();
            return;
        }

        if (!AppConfig.isTelegramConfigured(prefs.getTelegramBotToken(), prefs.getTelegramChatId())) {
            showSettingsDialog();
            Toast.makeText(this, "Enter Telegram Bot Token & Chat ID first.", Toast.LENGTH_SHORT).show();
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
            return;
        }

        startBotService();
    }

    private void startBotService() {
        Intent startIntent = new Intent(this, CloudServerService.class);
        startIntent.setAction(AppConfig.ACTION_START);
        ContextCompat.startForegroundService(this, startIntent);
    }

    private void renderBotState(CloudServerService.BotState state, String message) {
        if (state == CloudServerService.BotState.ONLINE) {
            badgeStatus.setBackgroundResource(R.drawable.bg_status_online);
            dotStatus.setBackgroundColor(ContextCompat.getColor(this, R.color.status_online_dot));
            tvStatusBadge.setText(R.string.status_online);
            tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_online_text));
            btnToggleBot.setText(R.string.btn_stop_bot);
            btnToggleBot.setBackgroundTintList(
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.danger_primary)));
        } else {
            badgeStatus.setBackgroundResource(R.drawable.bg_status_offline);
            dotStatus.setBackgroundColor(ContextCompat.getColor(this, R.color.status_offline_dot));
            tvStatusBadge.setText(R.string.status_offline);
            tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_offline_text));
            btnToggleBot.setText(R.string.btn_start_bot);
            btnToggleBot.setBackgroundTintList(
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.brand_primary)));
        }

        if (message != null && !message.isEmpty()) {
            tvStatusDetail.setText(message);
        }
    }

    private void copyDiagnosticsLog() {
        String text = tvDiagnostics == null ? "" : tvDiagnostics.getText().toString();
        if (text.isEmpty()) return;
        ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cb != null) {
            cb.setPrimaryClip(ClipData.newPlainText("PocketCloud Log", text));
            Toast.makeText(this, "Activity log copied", Toast.LENGTH_SHORT).show();
        }
    }

    private void runTelegramTest() {
        String token = prefs.getTelegramBotToken();
        String chatId = prefs.getTelegramChatId();
        Toast.makeText(this, "Sending test message to Telegram…", Toast.LENGTH_SHORT).show();
        TelegramBotService.sendTestMessage(token, chatId, (ok, detail) -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            new MaterialAlertDialogBuilder(this)
                    .setTitle(ok ? "Telegram Working" : "Telegram Test Failed")
                    .setMessage(detail + (ok ? "" : "\n\nTip: Open your bot in Telegram, tap START, and verify numeric Chat ID."))
                    .setPositiveButton("OK", null)
                    .show();
        }));
    }

    private void showSettingsDialog() {
        View view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null);
        TextInputEditText etBotToken = view.findViewById(R.id.etBotToken);
        TextInputEditText etChatId = view.findViewById(R.id.etChatId);
        TextInputEditText etRepo = view.findViewById(R.id.etGithubRepo);
        TextInputEditText etGithubToken = view.findViewById(R.id.etGithubToken);

        etBotToken.setText(prefs.getTelegramBotToken());
        etChatId.setText(prefs.getTelegramChatId());
        etRepo.setText(prefs.getGithubRepo());
        etGithubToken.setText(prefs.getGithubToken());

        new MaterialAlertDialogBuilder(this)
                .setTitle("Bot Settings")
                .setView(view)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (dialog, which) -> {
                    prefs.setTelegramBotToken(textOf(etBotToken));
                    prefs.setTelegramChatId(textOf(etChatId));
                    prefs.setGithubRepo(textOf(etRepo));
                    prefs.setGithubToken(textOf(etGithubToken));

                    refreshConfigSummary();
                    Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show();

                    if (CloudServerService.getCurrentState() == CloudServerService.BotState.ONLINE) {
                        Intent restart = new Intent(this, CloudServerService.class);
                        restart.setAction(AppConfig.ACTION_RESTART);
                        ContextCompat.startForegroundService(this, restart);
                    }
                })
                .show();
    }

    private void refreshConfigSummary() {
        boolean tgReady = AppConfig.isTelegramConfigured(
                prefs.getTelegramBotToken(), prefs.getTelegramChatId());
        tvTelegramSummary.setText("Telegram Bot: " + (tgReady ? "Configured" : "Not configured"));

        String repo = prefs.getGithubRepo();
        boolean repoReady = AppConfig.isValidGithubRepo(repo);
        tvRepoSummary.setText("OTA Updates: " + (repoReady ? repo : "Not configured"));
    }

    private boolean hasAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            legacyPermissionsLauncher.launch(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            });
        }
    }

    private boolean isBatteryOptimizationExempt() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    @SuppressLint("BatteryLife")
    private void requestBatteryExemption() {
        if (isBatteryOptimizationExempt()) {
            Toast.makeText(this, "Already exempt from battery optimization", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private void updatePermissionStatuses() {
        boolean storageOk = hasAllFilesAccess();
        tvStorageStatus.setText(storageOk
                ? "Granted · Ready to send photos & videos"
                : "Required to read photos & videos");
        btnStoragePerm.setText(storageOk ? "Granted" : "Grant");
        btnStoragePerm.setEnabled(!storageOk);

        boolean batteryOk = isBatteryOptimizationExempt();
        tvBatteryStatus.setText(batteryOk
                ? "Exempt · Bot stays alive in background"
                : "Prevents Android from stopping the bot");
        btnBatteryOpt.setText(batteryOk ? "Done" : "Exempt");
        btnBatteryOpt.setEnabled(!batteryOk);
    }

    private static String textOf(TextInputEditText editText) {
        return editText.getText() == null ? "" : editText.getText().toString().trim();
    }
}
