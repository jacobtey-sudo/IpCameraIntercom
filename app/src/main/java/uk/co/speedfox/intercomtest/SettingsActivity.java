package uk.co.speedfox.intercomtest;

import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Настройки панели, звука, замка и поведения приложения. */
public class SettingsActivity extends AppCompatActivity {

    private AppConfig config;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private EditText host;
    private EditText isapiPort;
    private EditText user;
    private EditText password;
    private EditText rtspPort;
    private EditText rtspPath;
    private EditText audioChannel;
    private Spinner codecSpinner;
    private Spinner unlockSpinner;
    private EditText outputId;
    private EditText pulseMs;
    private SwitchCompat triggerEnabled;
    private EditText triggerPort;
    private EditText triggerToken;
    private SwitchCompat alertStream;
    private SwitchCompat autoAnswer;
    private SwitchCompat kiosk;
    private SwitchCompat startOnBoot;
    private SwitchCompat backgroundMode;
    private SwitchCompat wallOnBoot;
    private SwitchCompat duplex;
    private SwitchCompat panelNoise;
    private SwitchCompat tuyaEnabled;
    private EditText tuyaMac;
    private EditText tuyaUuid;
    private EditText tuyaDeviceId;
    private EditText tuyaProductId;
    private EditText tuyaLocalKey;
    private EditText tuyaSecKey;
    private EditText mjpegPort;
    private TextView sensorTestStatus;
    private EditText wallPackage;
    private TextView permissionStatus;
    private TextView ringtoneName;
    private TextView testStatus;

    private static final int REQUEST_RINGTONE = 200;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        config = new AppConfig(this);

        host = findViewById(R.id.etHost);
        isapiPort = findViewById(R.id.etIsapiPort);
        user = findViewById(R.id.etUser);
        password = findViewById(R.id.etPassword);
        rtspPort = findViewById(R.id.etRtspPort);
        rtspPath = findViewById(R.id.etRtspPath);
        audioChannel = findViewById(R.id.etAudioChannel);
        codecSpinner = findViewById(R.id.spCodec);
        panelNoise = findViewById(R.id.swPanelNoise);
        unlockSpinner = findViewById(R.id.spUnlock);
        outputId = findViewById(R.id.etOutputId);
        pulseMs = findViewById(R.id.etPulse);
        triggerEnabled = findViewById(R.id.swTrigger);
        triggerPort = findViewById(R.id.etTriggerPort);
        triggerToken = findViewById(R.id.etTriggerToken);
        alertStream = findViewById(R.id.swAlertStream);
        autoAnswer = findViewById(R.id.swAutoAnswer);
        kiosk = findViewById(R.id.swKiosk);
        startOnBoot = findViewById(R.id.swStartOnBoot);
        backgroundMode = findViewById(R.id.swBackground);
        wallOnBoot = findViewById(R.id.swWallOnBoot);
        duplex = findViewById(R.id.swDuplex);
        tuyaEnabled = findViewById(R.id.swTuya);
        tuyaMac = findViewById(R.id.etTuyaMac);
        tuyaUuid = findViewById(R.id.etTuyaUuid);
        tuyaDeviceId = findViewById(R.id.etTuyaDevId);
        tuyaProductId = findViewById(R.id.etTuyaProductId);
        tuyaLocalKey = findViewById(R.id.etTuyaLocalKey);
        tuyaSecKey = findViewById(R.id.etTuyaSecKey);
        mjpegPort = findViewById(R.id.etMjpegPort);
        sensorTestStatus = findViewById(R.id.tvSensorTest);
        wallPackage = findViewById(R.id.etWallPackage);
        permissionStatus = findViewById(R.id.tvPermissionStatus);
        ringtoneName = findViewById(R.id.tvRingtone);
        testStatus = findViewById(R.id.tvTestStatus);

        setupSpinners();
        load();

        findViewById(R.id.btnSave).setOnClickListener(v -> save());
        findViewById(R.id.btnTest).setOnClickListener(v -> testConnection());
        findViewById(R.id.btnTestUnlock).setOnClickListener(v -> testUnlock());
        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnPickRingtone).setOnClickListener(v -> pickRingtone());
        findViewById(R.id.btnClearRingtone).setOnClickListener(v -> {
            config.setRingtoneUri("");
            updateRingtoneLabel();
            Toast.makeText(this, R.string.ringtone_reset_done, Toast.LENGTH_SHORT).show();
        });
        findViewById(R.id.btnOverlay).setOnClickListener(v -> openOverlaySettings());
        findViewById(R.id.btnBattery).setOnClickListener(v -> requestBatteryExemption());
        findViewById(R.id.btnOpenWall).setOnClickListener(v -> {
            if (!applyFields()) {
                return;
            }
            IntercomService.launchWallNow(this);
            Toast.makeText(this, R.string.wall_opening, Toast.LENGTH_SHORT).show();
        });
        findViewById(R.id.btnTestSensor).setOnClickListener(v -> testSensor());
        findViewById(R.id.btnTestRing).setOnClickListener(v -> {
            if (!applyFields()) {
                return;
            }
            IntercomService.ringNow(this);
            Toast.makeText(this, R.string.test_ring_started, Toast.LENGTH_SHORT).show();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionStatus();
    }

    private void openOverlaySettings() {
        Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName()));
        try {
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, R.string.permission_unavailable, Toast.LENGTH_SHORT).show();
        }
    }

    private void requestBatteryExemption() {
        Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + getPackageName()));
        try {
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, R.string.permission_unavailable, Toast.LENGTH_SHORT).show();
        }
    }

    private void updatePermissionStatus() {
        boolean overlay = Settings.canDrawOverlays(this);
        boolean battery = isIgnoringBattery();
        permissionStatus.setText(getString(R.string.permission_status,
                overlay ? getString(R.string.yes) : getString(R.string.no),
                battery ? getString(R.string.yes) : getString(R.string.no)));
    }

    private boolean isIgnoringBattery() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void setupSpinners() {
        String[] codecs = new String[AudioCodec.values().length];
        for (int i = 0; i < codecs.length; i++) {
            codecs[i] = AudioCodec.values()[i].getDisplayName();
        }
        ArrayAdapter<String> codecAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, codecs);
        codecAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        codecSpinner.setAdapter(codecAdapter);

        String[] modes = new String[UnlockMode.values().length];
        for (int i = 0; i < modes.length; i++) {
            modes[i] = UnlockMode.values()[i].getDisplayName();
        }
        ArrayAdapter<String> unlockAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, modes);
        unlockAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        unlockSpinner.setAdapter(unlockAdapter);
    }

    private void load() {
        host.setText(config.host());
        isapiPort.setText(String.valueOf(config.isapiPort()));
        user.setText(config.user());
        password.setText(config.password());
        rtspPort.setText(String.valueOf(config.rtspPort()));
        rtspPath.setText(config.rtspPath());
        audioChannel.setText(config.audioChannel());
        codecSpinner.setSelection(config.audioCodec().ordinal());
        unlockSpinner.setSelection(config.unlockMode().ordinal());
        outputId.setText(String.valueOf(config.outputId()));
        pulseMs.setText(String.valueOf(config.pulseMs()));
        triggerEnabled.setChecked(config.triggerEnabled());
        triggerPort.setText(String.valueOf(config.triggerPort()));
        triggerToken.setText(config.triggerToken());
        alertStream.setChecked(config.alertStreamEnabled());
        autoAnswer.setChecked(config.autoAnswer());
        kiosk.setChecked(config.kiosk());
        startOnBoot.setChecked(config.startOnBoot());
        backgroundMode.setChecked(config.backgroundMode());
        wallOnBoot.setChecked(config.wallOnBoot());
        duplex.setChecked(config.fullDuplex());
        panelNoise.setChecked(config.panelNoiseReduce());
        tuyaEnabled.setChecked(config.tuyaEnabled());
        tuyaMac.setText(config.tuyaMac());
        tuyaUuid.setText(config.tuyaUuid());
        tuyaDeviceId.setText(config.tuyaDeviceId());
        tuyaProductId.setText(config.tuyaProductId());
        tuyaLocalKey.setText(config.tuyaLocalKey());
        tuyaSecKey.setText(config.tuyaSecKey());
        mjpegPort.setText(String.valueOf(config.mjpegPort()));
        wallPackage.setText(config.wallPackage());
        updateRingtoneLabel();
        updatePermissionStatus();
    }

    private void save() {
        if (!applyFields()) {
            return;
        }
        IntercomService.reload(this);
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show();
        finish();
    }

    /** Записывает поля в конфиг. false — если адрес панели пустой. */
    private boolean applyFields() {
        String hostValue = text(host);
        if (hostValue.isEmpty()) {
            host.setError(getString(R.string.error_host));
            return false;
        }
        config.setHost(hostValue);
        config.setIsapiPort(intValue(isapiPort, 80));
        config.setUser(text(user));
        config.setPassword(text(password));
        config.setRtspPort(intValue(rtspPort, 554));
        config.setRtspPath(text(rtspPath));
        config.setAudioChannel(text(audioChannel));
        config.setAudioCodec(AudioCodec.values()[codecSpinner.getSelectedItemPosition()]);
        config.setUnlockMode(UnlockMode.values()[unlockSpinner.getSelectedItemPosition()]);
        config.setOutputId(intValue(outputId, 1));
        config.setPulseMs(intValue(pulseMs, 600));
        config.setTriggerEnabled(triggerEnabled.isChecked());
        config.setTriggerPort(intValue(triggerPort, 8080));
        config.setTriggerToken(text(triggerToken));
        config.setAlertStreamEnabled(alertStream.isChecked());
        config.setAutoAnswer(autoAnswer.isChecked());
        config.setKiosk(kiosk.isChecked());
        config.setStartOnBoot(startOnBoot.isChecked());
        config.setBackgroundMode(backgroundMode.isChecked());
        config.setWallOnBoot(wallOnBoot.isChecked());
        config.setFullDuplex(duplex.isChecked());
        config.setPanelNoiseReduce(panelNoise.isChecked());
        config.setTuyaEnabled(tuyaEnabled.isChecked());
        config.setTuyaMac(text(tuyaMac));
        config.setTuyaUuid(text(tuyaUuid));
        config.setTuyaDeviceId(text(tuyaDeviceId));
        config.setTuyaProductId(text(tuyaProductId));
        config.setTuyaLocalKey(text(tuyaLocalKey));
        config.setTuyaSecKey(text(tuyaSecKey));
        config.setMjpegPort(intValue(mjpegPort, AppConfig.DEFAULT_MJPEG_PORT));
        config.setWallPackage(text(wallPackage));
        return true;
    }

    /** Читает /status у локального MJPEG-сервера датчика (127.0.0.1). */
    private void testSensor() {
        final int port = intValue(mjpegPort, AppConfig.DEFAULT_MJPEG_PORT);
        sensorTestStatus.setText(R.string.sensor_testing);
        executor.execute(() -> {
            String result;
            HttpURLConnection conn = null;
            try {
                URL url = new URL("http://127.0.0.1:" + port + "/status");
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(2500);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                if (code != 200) {
                    throw new IOException("HTTP " + code);
                }
                StringBuilder sb = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (sb.length() > 0) {
                            sb.append('\n');
                        }
                        sb.append(line);
                    }
                }
                result = sb.toString();
            } catch (Exception e) {
                result = getString(R.string.sensor_test_error, port, e.getMessage());
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
            final String message = result;
            runOnUiThread(() -> sensorTestStatus.setText(message));
        });
    }

    // ==== Мелодия вызова ================================================

    private void updateRingtoneLabel() {
        String uri = config.ringtoneUri();
        if (uri.isEmpty()) {
            ringtoneName.setText(R.string.ringtone_default);
        } else {
            ringtoneName.setText(displayName(uri));
        }
    }

    private void pickRingtone() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("audio/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_RINGTONE);
        } catch (Exception e) {
            Toast.makeText(this, R.string.ringtone_no_picker, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_RINGTONE || resultCode != RESULT_OK
                || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // некоторые провайдеры не дают постоянный доступ — прочитаем как есть
        }
        config.setRingtoneUri(uri.toString());
        updateRingtoneLabel();
        Toast.makeText(this, R.string.ringtone_set, Toast.LENGTH_SHORT).show();
    }

    /** Понятное имя файла мелодии по content-URI. */
    private String displayName(String uriString) {
        Uri uri = Uri.parse(uriString);
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // провайдер недоступен — покажем как есть
        }
        String path = uri.getLastPathSegment();
        return path == null ? "Мелодия" : path;
    }

    private void testConnection() {
        final String hostValue = text(host);
        if (hostValue.isEmpty()) {
            host.setError(getString(R.string.error_host));
            return;
        }
        testStatus.setText(R.string.testing);
        final IsapiClient client = new IsapiClient(hostValue, intValue(isapiPort, 80),
                text(user), text(password));
        executor.execute(() -> {
            String result;
            try {
                result = getString(R.string.test_ok, client.deviceSummary());
            } catch (Exception e) {
                result = getString(R.string.test_error, e.getMessage());
            } finally {
                client.close();
            }
            final String message = result;
            runOnUiThread(() -> testStatus.setText(message));
        });
    }

    private void testUnlock() {
        final String hostValue = text(host);
        if (hostValue.isEmpty()) {
            host.setError(getString(R.string.error_host));
            return;
        }
        final UnlockMode mode = UnlockMode.values()[unlockSpinner.getSelectedItemPosition()];
        final int output = intValue(outputId, 1);
        final int pulse = intValue(pulseMs, 600);
        testStatus.setText(R.string.unlocking);
        final IsapiClient client = new IsapiClient(hostValue, intValue(isapiPort, 80),
                text(user), text(password));
        executor.execute(() -> {
            String result;
            try {
                client.unlock(mode, output, pulse);
                result = getString(R.string.unlock_ok);
            } catch (Exception e) {
                result = getString(R.string.test_error, e.getMessage());
            } finally {
                client.close();
            }
            final String message = result;
            runOnUiThread(() -> testStatus.setText(message));
        });
    }

    private static String text(EditText field) {
        return field.getText() == null ? "" : field.getText().toString().trim();
    }

    private static int intValue(EditText field, int def) {
        String value = text(field);
        if (value.isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}
