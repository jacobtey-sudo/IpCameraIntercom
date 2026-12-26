package uk.co.speedfox.intercomtest;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.alexvas.rtsp.widget.RtspSurfaceView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Экран домофона: видео с панели и состояния «Ожидание → Звонок → Разговор →
 * Дверь открыта». Оформление и переходы повторяют вариант SentX, но вся рабочая
 * логика (RTSP, TwoWayAudio, замок) остаётся нашей.
 */
public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MainActivity";
    public static final String ACTION_RING = "uk.co.speedfox.intercomtest.RING_SCREEN";
    public static final String EXTRA_RING_SOURCE = "ring_source";

    private static final int REQUEST_PERMISSIONS = 100;
    private static final long OPENED_HOLD_MS = 6_000;
    private static final long AUTO_ANSWER_DELAY_MS = 1_500;
    /** Максимальная длительность нажатия, считающегося тапом для двойного тапа. */
    private static final long TALK_TAP_MAX_MS = 350;

    /** Состояние экрана домофона. */
    private enum Phase {IDLE, RINGING, TALKING, OPENED}

    private AppConfig config;

    // Видео
    private RtspSurfaceView screen;
    private String currentRtspUrl;
    private String currentRtspUser;
    private String currentRtspPassword;
    private ImageView snapshotView;
    private volatile IsapiClient snapshotClient;
    private ExecutorService snapshotExecutor;
    private volatile boolean videoFrameSeen;
    private int snapshotGeneration;

    // Экраны-оверлеи
    private View idleOverlay;
    private View incomingOverlay;
    private View talkingOverlay;

    // Ожидание
    private View statusDot;
    private TextView statusText;
    private TextView clockText;
    private TextView dateText;
    private TextView addressText;
    private TextView idleHintText;
    private TextView batteryText;
    private View settingsButton;
    private View reconnectButton;

    // Звонок
    private TextView callSource;
    private View answerButton;
    private View declineButton;

    // Разговор
    private TextView timerText;
    private TextView openedBadge;
    private TextView errorText;
    private View openDoorButton;
    private ImageView openDoorIcon;
    private TextView openDoorLabel;
    private View talkButton;
    private ImageView talkIcon;
    private TextView talkLabel;
    private ImageView muteButton;
    private View hangupButton;

    private TwoWayAudio audio;
    private IsapiClient audioClient;
    private boolean speakerMuted;
    private boolean pendingTalk;
    private boolean talkLatched;
    private boolean secondTapCandidate;
    private long lastTalkTapAt;
    private long talkDownAt;
    private boolean resumed;
    private Phase phase = Phase.IDLE;
    private int talkSeconds;
    private String lastStatus = "Готов";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private BroadcastReceiver batteryReceiver;

    private final Runnable clearStatus = () -> setStatus(lastStatus, 0);

    private final Runnable clearCallError = () -> errorText.setVisibility(View.GONE);

    private final Runnable openedReset = () -> {
        if (phase == Phase.OPENED) {
            phase = Phase.TALKING;
            openedBadge.setVisibility(View.GONE);
        }
    };

    private final Runnable autoAnswer = () -> {
        if (!resumed) {
            return;
        }
        if (phase == Phase.RINGING) {
            answerCall();
        }
    };

    private final Runnable secondTick = new Runnable() {
        @Override
        public void run() {
            if (phase == Phase.TALKING || phase == Phase.OPENED) {
                talkSeconds++;
                timerText.setText(formatDuration(talkSeconds));
                handler.postDelayed(this, 1000);
            }
        }
    };

    private final Runnable clockTick = new Runnable() {
        @Override
        public void run() {
            Date now = new Date();
            clockText.setText(new SimpleDateFormat("HH:mm", Locale.getDefault()).format(now));
            dateText.setText(new SimpleDateFormat("EEEE, d MMMM", new Locale("ru")).format(now));
            handler.postDelayed(this, 20_000);
        }
    };

    private final CallBus.Listener busListener = new CallBus.Listener() {
        @Override
        public void onRing(String source) {
            handleRing(source);
        }

        @Override
        public void onRingEnded() {
            if (phase == Phase.RINGING) {
                if (config.backgroundMode()) {
                    leaveCallScreen();
                } else {
                    setPhase(Phase.IDLE);
                }
            }
        }

        @Override
        public void onUnlockResult(boolean success, String message) {
            if (success) {
                if (phase == Phase.TALKING || phase == Phase.OPENED) {
                    enterOpened();
                }
            } else {
                setCallError(message);
            }
        }

        @Override
        public void onStatus(String message) {
            if (phase == Phase.TALKING || phase == Phase.OPENED) {
                setCallError(message);
            } else {
                setStatus(message, 6000);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        config = new AppConfig(this);
        snapshotExecutor = Executors.newSingleThreadExecutor();
        setContentView(R.layout.activity_main);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        }

        bindViews();
        wireVideo();
        wireButtons();

        batteryReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                updateBattery(intent);
            }
        };
        Intent battery = registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null) {
            updateBattery(battery);
        }

        handler.post(clockTick);
        CallBus.add(busListener);
        updateMuteVisual();
        addressText.setText(config.host().isEmpty() ? getString(R.string.idle_not_configured) : config.host());
        setPhase(Phase.IDLE);
        requestPermissions();
        IntercomService.start(this);

        if (ACTION_RING.equals(getIntent().getAction())) {
            handleRing(getIntent().getStringExtra(EXTRA_RING_SOURCE));
        }
    }

    private void bindViews() {
        screen = findViewById(R.id.screen);
        snapshotView = findViewById(R.id.snapshotView);
        idleOverlay = findViewById(R.id.idleOverlay);
        incomingOverlay = findViewById(R.id.incomingOverlay);
        talkingOverlay = findViewById(R.id.talkingOverlay);

        statusDot = findViewById(R.id.statusDot);
        statusText = findViewById(R.id.statusText);
        clockText = findViewById(R.id.clockText);
        dateText = findViewById(R.id.dateText);
        addressText = findViewById(R.id.addressText);
        idleHintText = findViewById(R.id.idleHintText);
        batteryText = findViewById(R.id.batteryText);
        settingsButton = findViewById(R.id.settingsButton);
        reconnectButton = findViewById(R.id.reconnectButton);

        callSource = findViewById(R.id.callSource);
        answerButton = findViewById(R.id.answerButton);
        declineButton = findViewById(R.id.declineButton);

        timerText = findViewById(R.id.timerText);
        openedBadge = findViewById(R.id.openedBadge);
        errorText = findViewById(R.id.errorText);
        openDoorButton = findViewById(R.id.openDoorButton);
        openDoorIcon = findViewById(R.id.openDoorIcon);
        openDoorLabel = findViewById(R.id.openDoorLabel);
        talkButton = findViewById(R.id.talkButton);
        talkIcon = findViewById(R.id.talkIcon);
        talkLabel = findViewById(R.id.talkLabel);
        muteButton = findViewById(R.id.muteButton);
        hangupButton = findViewById(R.id.hangupButton);
    }

    private void wireVideo() {
        screen.setStatusListener(new RtspSurfaceView.RtspStatusListener() {
            @Override
            public void onRtspStatusConnecting() {
                reportVideo("Видео: подключение…", false, 0);
            }

            @Override
            public void onRtspStatusConnected() {
                reportVideo("Видео подключено", true, 3000);
            }

            @Override
            public void onRtspStatusDisconnected() {
                reportVideo("Видео отключено", false, 0);
            }

            @Override
            public void onRtspStatusFailedUnauthorized() {
                reportVideo("Видео: неверный логин или пароль", false, 0);
            }

            @Override
            public void onRtspStatusFailed(String reason) {
                reportVideo("Видео: " + reason, false, 0);
            }

            @Override
            public void onRtspFirstFrameRendered() {
                videoFrameSeen = true;
                Log.i(TAG, "Видео: первый кадр RTSP");
                hideSnapshot();
                reportVideo("Видео работает", true, 2000);
            }
        });
    }

    private void wireButtons() {
        openDoorButton.setOnClickListener(v -> {
            setCallInfo(getString(R.string.unlocking), 0);
            IntercomService.unlock(this);
        });

        talkButton.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    talkDownAt = SystemClock.elapsedRealtime();
                    secondTapCandidate = !talkLatched && lastTalkTapAt > 0
                            && talkDownAt - lastTalkTapAt <= ViewConfiguration.getDoubleTapTimeout();
                    if (talkLatched) {
                        // Микрофон уже зафиксирован: палец не меняет состояние,
                        // одиночный тап выключит его на отпускании.
                        return true;
                    }
                    setTalkPressed(true);
                    startTalking();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    long now = SystemClock.elapsedRealtime();
                    boolean tap = event.getActionMasked() == MotionEvent.ACTION_UP
                            && now - talkDownAt <= TALK_TAP_MAX_MS;
                    if (talkLatched) {
                        if (tap) {
                            unlatchTalk();
                        }
                        return true;
                    }
                    if (tap && secondTapCandidate) {
                        secondTapCandidate = false;
                        lastTalkTapAt = 0;
                        latchTalk();
                        return true;
                    }
                    secondTapCandidate = false;
                    if (tap) {
                        lastTalkTapAt = now;
                    } else {
                        lastTalkTapAt = 0;
                    }
                    setTalkPressed(false);
                    stopTalking();
                    return true;
                }
                default:
                    return false;
            }
        });

        muteButton.setOnClickListener(v -> {
            speakerMuted = !speakerMuted;
            if (audio != null) {
                audio.setSpeakerMuted(speakerMuted);
            }
            updateMuteVisual();
            setCallInfo(speakerMuted ? "Динамик выключен" : "Динамик включён", 2000);
        });

        hangupButton.setOnClickListener(v -> hangUp());

        reconnectButton.setOnClickListener(v -> {
            setStatus("Проверка связи…", 3000);
            IntercomService.reload(this);
        });

        settingsButton.setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));

        answerButton.setOnClickListener(v -> answerCall());
        declineButton.setOnClickListener(v -> declineCall());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (ACTION_RING.equals(intent.getAction())) {
            handleRing(intent.getStringExtra(EXTRA_RING_SOURCE));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (phase != Phase.IDLE) {
            startVideo();
        }
        addressText.setText(config.host().isEmpty() ? getString(R.string.idle_not_configured) : config.host());
        if (phase == Phase.RINGING && config.autoAnswer() && audio == null) {
            handler.postDelayed(autoAnswer, 1000);
        }
        if (config.kiosk() && !config.backgroundMode()) {
            try {
                startLockTask();
            } catch (Exception e) {
                Log.w(TAG, "Киоск-режим недоступен: " + e.getMessage());
            }
        }
        if (config.tuyaEnabled()) {
            requestPermissions();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        stopAudio();
        screen.stop();
        handler.removeCallbacks(autoAnswer);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        CallBus.remove(busListener);
        handler.removeCallbacksAndMessages(null);
        if (snapshotExecutor != null) {
            snapshotExecutor.shutdownNow();
        }
        IsapiClient snapClient = snapshotClient;
        snapshotClient = null;
        if (snapClient != null) {
            snapClient.close();
        }
        if (batteryReceiver != null) {
            try {
                unregisterReceiver(batteryReceiver);
            } catch (IllegalArgumentException ignored) {
                // уже отписались
            }
        }
        stopAudio();
        IsapiClient client = audioClient;
        audioClient = null;
        if (client != null) {
            client.close();
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    // ==== Видео =========================================================

    private void startVideo() {
        if (!resumed || screen.isStarted()) {
            return;
        }
        String url = config.rtspUrl();
        if (!url.equals(currentRtspUrl)
                || !config.user().equals(currentRtspUser)
                || !config.password().equals(currentRtspPassword)) {
            screen.stop();
            screen.init(Uri.parse(url), config.user(), config.password());
            currentRtspUrl = url;
            currentRtspUser = config.user();
            currentRtspPassword = config.password();
        }
        screen.start(true, false);
    }

    private void stopVideo() {
        screen.stop();
    }

    // ==== Мгновенный снимок =============================================

    /**
     * Пока RTSP устанавливает соединение, показываем JPEG с ISAPI. На локальной
     * сети снимок приходит за доли секунды, поэтому лицо посетителя видно сразу.
     */
    private void loadSnapshot() {
        if (snapshotExecutor == null || snapshotExecutor.isShutdown()
                || config.host().isEmpty()) {
            return;
        }
        final int channel = config.snapshotChannel();
        final int generation = ++snapshotGeneration;
        snapshotExecutor.execute(() -> {
            byte[] jpeg = CallSnapshot.fresh(20_000);
            boolean fromCache = jpeg != null;
            if (jpeg == null) {
                // Сервис начинает качать снимок одновременно со звонком.
                // Даём ему до 600 мс, чтобы не дублировать запрос.
                for (int i = 0; i < 6 && jpeg == null; i++) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    jpeg = CallSnapshot.fresh(20_000);
                }
                fromCache = jpeg != null;
            }
            if (jpeg == null) {
                try {
                    IsapiClient client = snapshotClient;
                    if (client == null) {
                        client = new IsapiClient(config.host(), config.isapiPort(),
                                config.user(), config.password());
                        snapshotClient = client;
                    }
                    jpeg = client.snapshot(channel);
                } catch (Exception e) {
                    Log.w(TAG, "Снимок панели: " + e.getMessage());
                    return;
                }
            }
            Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (bitmap == null) {
                Log.w(TAG, "Снимок панели: JPEG не декодировался");
                return;
            }
            final boolean cached = fromCache;
            runOnUiThread(() -> {
                if (generation != snapshotGeneration || videoFrameSeen
                        || phase == Phase.IDLE || isFinishing() || isDestroyed()) {
                    return;
                }
                snapshotView.setImageBitmap(bitmap);
                snapshotView.setVisibility(View.VISIBLE);
                snapshotView.setAlpha(1f);
                Log.i(TAG, "Снимок панели показан" + (cached ? " (из кэша)" : ""));
            });
        });
    }

    private void hideSnapshot() {
        if (snapshotView == null || snapshotView.getVisibility() != View.VISIBLE) {
            return;
        }
        snapshotView.animate().cancel();
        snapshotView.animate().alpha(0f).setDuration(220).withEndAction(() -> {
            snapshotView.setVisibility(View.GONE);
            snapshotView.setImageDrawable(null);
            snapshotView.setAlpha(1f);
        }).start();
    }

    /** Статус видео. В заставке видео не идёт — сообщения плеера игнорируем. */
    private void reportVideo(String text, boolean online, long clearAfterMs) {
        if (phase == Phase.IDLE) {
            return;
        }
        if (online) {
            setCallInfo(text, clearAfterMs);
        } else {
            setCallError(text, clearAfterMs);
        }
    }

    // ==== Состояния экрана ==============================================

    private void setPhase(Phase next) {
        Phase previous = phase;
        phase = next;
        idleOverlay.setVisibility(next == Phase.IDLE ? View.VISIBLE : View.GONE);
        incomingOverlay.setVisibility(next == Phase.RINGING ? View.VISIBLE : View.GONE);
        talkingOverlay.setVisibility(
                next == Phase.TALKING || next == Phase.OPENED ? View.VISIBLE : View.GONE);

        if (next == Phase.RINGING && previous != Phase.RINGING) {
            // При повторном звонке поверх уже идущего видео снапшот не нужен:
            // иначе он останется висеть, потому что первого кадра больше не будет.
            videoFrameSeen = false;
        }
        if (next == Phase.RINGING || next == Phase.TALKING || next == Phase.OPENED) {
            startVideo();
        }

        handler.removeCallbacks(secondTick);
        if (next == Phase.TALKING || next == Phase.OPENED) {
            handler.post(secondTick);
        }
        if (next != Phase.OPENED) {
            openedBadge.setVisibility(View.GONE);
        }
        if (next == Phase.IDLE) {
            videoFrameSeen = false;
            snapshotGeneration++;
            hideSnapshot();
            stopVideo();
            statusText.setText(R.string.idle_ready);
            statusDot.setBackgroundTintList(ColorStateList.valueOf(color(R.color.sky)));
            idleHintText.setVisibility(config.host().isEmpty() ? View.VISIBLE : View.GONE);
            talkSeconds = 0;
            timerText.setText(formatDuration(0));
            handler.removeCallbacks(openedReset);
            errorText.setVisibility(View.GONE);
        }
    }

    private void enterOpened() {
        phase = Phase.OPENED;
        openedBadge.setVisibility(View.VISIBLE);
        errorText.setVisibility(View.GONE);
        handler.removeCallbacks(openedReset);
        handler.postDelayed(openedReset, OPENED_HOLD_MS);
    }

    // ==== Звонок ========================================================

    private void handleRing(String source) {
        if (phase == Phase.TALKING || phase == Phase.OPENED) {
            return;
        }
        callSource.setText(getString(R.string.call_source, source == null ? "панель" : source));
        setPhase(Phase.RINGING);
        if (!videoFrameSeen) {
            loadSnapshot();
        }
        vibrate();
        handler.removeCallbacks(autoAnswer);
        if (config.autoAnswer()) {
            handler.postDelayed(autoAnswer, AUTO_ANSWER_DELAY_MS);
        }
    }

    private void answerCall() {
        handler.removeCallbacks(autoAnswer);
        setPhase(Phase.TALKING);
        talkSeconds = 0;
        timerText.setText(formatDuration(0));
        IntercomService.clearCall(this);
        startAudio();
    }

    private void declineCall() {
        handler.removeCallbacks(autoAnswer);
        IntercomService.clearCall(this);
        if (config.backgroundMode()) {
            leaveCallScreen();
            return;
        }
        setPhase(Phase.IDLE);
        stopAudio();
    }

    private void hangUp() {
        IntercomService.clearCall(this);
        if (config.backgroundMode()) {
            leaveCallScreen();
            return;
        }
        setPhase(Phase.IDLE);
        setStatus("Вызов завершён", 1500);
        stopAudio();
    }

    /** В фоновом режиме закрывает экран звонка и возвращает видеостену. */
    private void leaveCallScreen() {
        pendingTalk = false;
        setTalkPressed(false);
        stopAudio();
        if (screen != null) {
            screen.stop();
        }
        if (config.backgroundMode()) {
            finishAndRemoveTask();
        }
    }

    @Override
    public void onBackPressed() {
        // В фоновом режиме «Назад» = отбой/отклонение и возврат к видеостене,
        // а не выход в лаунчер.
        if (config.backgroundMode()) {
            if (phase == Phase.RINGING) {
                declineCall();
            } else if (phase == Phase.TALKING || phase == Phase.OPENED) {
                hangUp();
            } else {
                leaveCallScreen();
            }
            return;
        }
        super.onBackPressed();
    }

    private void vibrate() {
        Vibrator vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        if (vibrator == null || !vibrator.hasVibrator()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 400, 200, 400}, -1));
        } else {
            vibrator.vibrate(new long[]{0, 400, 200, 400}, -1);
        }
    }

    // ==== Звук ==========================================================

    private void startTalking() {
        if (audio != null && audio.isRunning()) {
            audio.setDuplex(config.fullDuplex() && talkLatched);
            audio.setTalking(true);
            return;
        }
        pendingTalk = true;
        startAudio();
    }

    private void stopTalking() {
        pendingTalk = false;
        if (audio != null) {
            audio.setDuplex(config.fullDuplex() && talkLatched);
            audio.setTalking(false);
        }
    }

    /** Двойной тап: микрофон остаётся включённым, пока не тапнешь ещё раз. */
    private void latchTalk() {
        talkLatched = true;
        pendingTalk = true;
        setTalkPressed(true);
        startTalking();
        setCallInfo(getString(config.fullDuplex()
                ? R.string.ptt_duplex_hint : R.string.ptt_latched_hint), 3500);
        Log.i(TAG, "Микрофон зафиксирован");
    }

    /** Одиночный тап по зафиксированному микрофону: выключаем передачу. */
    private void unlatchTalk() {
        talkLatched = false;
        secondTapCandidate = false;
        lastTalkTapAt = 0;
        setTalkPressed(false);
        stopTalking();
        Log.i(TAG, "Микрофон снят с фиксации");
    }

    private void startAudio() {
        if (!hasMicPermission()) {
            requestPermissions();
            Toast.makeText(this, R.string.need_mic, Toast.LENGTH_LONG).show();
            return;
        }
        if (audio != null && audio.isRunning()) {
            return;
        }
        if (audio != null) {
            audio.stop();
            audio = null;
        }
        if (audioClient != null) {
            audioClient.close();
        }

        final TwoWayAudio.Callback callback = new TwoWayAudio.Callback() {
            @Override
            public void onStarted(AudioCodec codec, String channelId) {
                setCallInfo(getString(R.string.audio_started, codec.getDisplayName(), channelId), 4000);
                if (pendingTalk && audio != null) {
                    pendingTalk = false;
                    audio.setDuplex(config.fullDuplex() && talkLatched);
                    audio.setTalking(true);
                }
            }

            @Override
            public void onError(String message) {
                talkLatched = false;
                lastTalkTapAt = 0;
                setTalkPressed(false);
                setCallError(message);
            }

            @Override
            public void onStopped() {
                audio = null;
            }
        };

        audioClient = new IsapiClient(config.host(), config.isapiPort(), config.user(), config.password());
        audio = new TwoWayAudio(this, audioClient, config.audioChannel(), config.audioCodec(), callback);
        audio.setSpeakerMuted(speakerMuted);
        audio.setDuplex(config.fullDuplex() && talkLatched);
        audio.start();
    }

    private void stopAudio() {
        talkLatched = false;
        secondTapCandidate = false;
        lastTalkTapAt = 0;
        pendingTalk = false;
        setTalkPressed(false);
        TwoWayAudio current = audio;
        audio = null;
        if (current != null) {
            current.stop();
        }
    }

    private void setTalkPressed(boolean pressed) {
        talkButton.setBackgroundTintList(ColorStateList.valueOf(color(
                pressed ? R.color.amber : R.color.panel_high)));
        talkIcon.setImageTintList(ColorStateList.valueOf(color(
                pressed ? R.color.amber_content : R.color.amber)));
        if (pressed && talkLatched) {
            talkLabel.setText(R.string.ptt_latched);
        } else {
            talkLabel.setText(pressed ? R.string.ptt_talking : R.string.ptt_hold);
        }
        talkLabel.setTextColor(color(pressed ? R.color.amber_content : R.color.text_secondary));
    }

    private void updateMuteVisual() {
        muteButton.setImageResource(speakerMuted ? R.drawable.ic_volume_off : R.drawable.ic_volume_up);
        muteButton.setContentDescription(getString(speakerMuted ? R.string.mute_on : R.string.mute_off));
    }

    // ==== Разрешения ====================================================

    private void requestPermissions() {
        List<String> needed = new ArrayList<>();
        if (!hasMicPermission()) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (config.tuyaEnabled()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                        != PackageManager.PERMISSION_GRANTED) {
                    needed.add(Manifest.permission.BLUETOOTH_SCAN);
                }
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                        != PackageManager.PERMISSION_GRANTED) {
                    needed.add(Manifest.permission.BLUETOOTH_CONNECT);
                }
            } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
            }
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), REQUEST_PERMISSIONS);
        }
    }

    private boolean hasMicPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS) {
            for (int i = 0; i < permissions.length; i++) {
                if (Manifest.permission.RECORD_AUDIO.equals(permissions[i])
                        && grantResults[i] != PackageManager.PERMISSION_GRANTED) {
                    setCallError(getString(R.string.need_mic));
                }
            }
        }
    }

    // ==== Мелочи ========================================================

    private void updateBattery(Intent intent) {
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        if (level >= 0 && scale > 0) {
            int percent = Math.round(level * 100f / scale);
            batteryText.setText(getString(charging ? R.string.battery_charging : R.string.battery,
                    percent));
        }
    }

    private void setStatus(String text, long clearAfterMs) {
        lastStatus = text;
        statusText.setText(text);
        handler.removeCallbacks(clearStatus);
        if (clearAfterMs > 0) {
            handler.postDelayed(clearStatus, clearAfterMs);
        }
    }

    /** Баннер ошибки на экране разговора. clearAfterMs=0 — не скрывать. */
    private void setCallError(String text) {
        setCallError(text, 6000);
    }

    private void setCallError(String text, long clearAfterMs) {
        showBanner(text, clearAfterMs, true);
    }

    /** Нейтральная подсказка (не ошибка): «Звук включён», «Открываю замок…» и т.п. */
    private void setCallInfo(String text) {
        setCallInfo(text, 6000);
    }

    private void setCallInfo(String text, long clearAfterMs) {
        showBanner(text, clearAfterMs, false);
    }

    private void showBanner(String text, long clearAfterMs, boolean error) {
        errorText.setText(text);
        errorText.setTextColor(color(error ? R.color.decline_red : R.color.text_primary));
        errorText.setBackgroundResource(error ? R.drawable.bg_badge_error : R.drawable.bg_badge_info);
        errorText.setVisibility(View.VISIBLE);
        handler.removeCallbacks(clearCallError);
        if (clearAfterMs > 0) {
            handler.postDelayed(clearCallError, clearAfterMs);
        }
    }

    private int color(int res) {
        return ContextCompat.getColor(this, res);
    }

    private static String formatDuration(int seconds) {
        return String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60);
    }
}
