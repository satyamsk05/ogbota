package com.personalcloud.fileserver;

import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.textfield.TextInputEditText;

public class BotSettingsActivity extends AppCompatActivity {

    private PrefsManager prefs;
    private TextInputEditText etBotToken;
    private TextInputEditText etChatId;
    private TextInputEditText etSmsPhone;
    private TextInputEditText etRepo;
    private TextInputEditText etGithubToken;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_bot_settings);

        prefs = new PrefsManager(this);
        etBotToken = findViewById(R.id.etBotToken);
        etChatId = findViewById(R.id.etChatId);
        etSmsPhone = findViewById(R.id.etSmsPhone);
        etRepo = findViewById(R.id.etGithubRepo);
        etGithubToken = findViewById(R.id.etGithubToken);

        etRepo.setText(prefs.getGithubRepo());
        etSmsPhone.setText(prefs.getSmsPhoneNumber());

        findViewById(R.id.btnSettingsBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnSettingsCancel).setOnClickListener(v -> finish());
        findViewById(R.id.btnSettingsSave).setOnClickListener(v -> saveSettings());
    }

    private void saveSettings() {
        String newToken = textOf(etBotToken);
        String newChatId = textOf(etChatId);
        String newGithubToken = textOf(etGithubToken);

        if (!newToken.isEmpty()) {
            prefs.setTelegramBotToken(newToken);
        }
        if (!newChatId.isEmpty()) {
            prefs.setTelegramChatId(newChatId);
        }
        prefs.setGithubRepo(textOf(etRepo));
        if (!newGithubToken.isEmpty()) {
            prefs.setGithubToken(newGithubToken);
        }
        prefs.setSmsPhoneNumber(textOf(etSmsPhone));

        Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show();

        if (CloudServerService.getCurrentState() == CloudServerService.BotState.ONLINE) {
            Intent restart = new Intent(this, CloudServerService.class);
            restart.setAction(AppConfig.ACTION_RESTART);
            ContextCompat.startForegroundService(this, restart);
        }
        // When offline, MainActivity.onResume() starts the bot on return.
        finish();
    }

    private static String textOf(TextInputEditText editText) {
        return editText.getText() == null ? "" : editText.getText().toString().trim();
    }
}
