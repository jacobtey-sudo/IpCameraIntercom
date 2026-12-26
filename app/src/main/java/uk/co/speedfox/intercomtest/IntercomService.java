package uk.co.speedfox.intercomtest;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Фоновый сервис домофона: слушает alertStream панели, принимает HTTP-триггеры
 * и открывает замок. Двусторонний звук живёт в MainActivity, чтобы микрофон
 * использовался только когда приложение действительно на экране.
 */
public class IntercomService extends Service {

    private static final String TAG = "IntercomService";

    public static final String ACTION_START = "uk.co.speedfox.intercomtest.START";
    public static final String ACTION_RELOAD = "uk.co.speedfox.intercomtest.RELOAD";
    public static final String ACTION_UNLOCK = "uk.co.speedfox.intercomtest.UNLOCK";
    public static final String ACTION_RING = "uk.co.speedfox.intercomtest.RING";
    public static final String ACTION_CLEAR_CALL = "uk.co.speedfox.intercomtest.CLEAR_CALL";
    public static final String ACTION_LAUNCH_WALL = "uk.co.speedfox.intercomtest.LAUNCH_WALL";
    public static final String EXTRA_LAUNCH_WALL = "launch_wall";

    private static final String CHANNEL_SERVICE = "intercom_service";
    // Канал звонков намеренно без звука: мелодию играет сам сервис (своя мелодия
    // или системный звонок), иначе звук был бы двойным. v2 — чтобы на уже
    // установленных устройствах канал пересоздался без встроенного звука.
    private static final String CHANNEL_CALLS = "intercom_calls_v2";
    private static final int ID_NOTIFICATION_SERVICE = 1001;
    private static final int ID_NOTIFICATION_CALL = 1002;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    // Отдельный поток: снимок не должен ждать проверок тревог и наоборот.
    private final ExecutorService snapshotExecutor = Executors.newSingleThreadExecutor();
    private final Object ringLock = new Object();

    private AppConfig config;
    private volatile IsapiClient client;
    private TriggerServer triggerServer;
    private SensorState sensorState;
    private TuyaBleSensor tuyaSensor;
    private TempCameraServer tempServer;
    private PowerManager.WakeLock wakeLock;
    private Thread alertThread;
    private volatile boolean alertRunning;
    private volatile String linkStatus = "Запуск…";
    private long lastRingAt;
    private volatile boolean callNotificationShown;
    private MediaPlayer ringPlayer;

    public static void start(Context context) {
        Intent intent = new Intent(context, IntercomService.class).setAction(ACTION_START);
        ContextCompat.startForegroundService(context, intent);
    }

    /** Запуск после загрузки: дополнительно поднять видеостену (если включено). */
    public static void startOnBoot(Context context) {
        Intent intent = new Intent(context, IntercomService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_LAUNCH_WALL, true);
        ContextCompat.startForegroundService(context, intent);
    }

    /** Тестовый звонок из настроек. */
    public static void ringNow(Context context) {
        Intent intent = new Intent(context, IntercomService.class).setAction(ACTION_RING);
        ContextCompat.startForegroundService(context, intent);
    }

    /** Открыть приложение видеостены (кнопка из настроек). */
    public static void launchWallNow(Context context) {
        Intent intent = new Intent(context, IntercomService.class).setAction(ACTION_LAUNCH_WALL);
        ContextCompat.startForegroundService(context, intent);
    }

    public static void reload(Context context) {
        Intent intent = new Intent(context, IntercomService.class).setAction(ACTION_RELOAD);
        ContextCompat.startForegroundService(context, intent);
    }

    public static void unlock(Context context) {
        Intent intent = new Intent(context, IntercomService.class).setAction(ACTION_UNLOCK);
        ContextCompat.startForegroundService(context, intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        config = new AppConfig(this);
        createNotificationChannels();
        startForeground(ID_NOTIFICATION_SERVICE, buildServiceNotification("Домофон работает", linkStatus));

        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        if (powerManager != null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IpCameraIntercom:service");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }

        client = new IsapiClient(config.host(), config.isapiPort(), config.user(), config.password());
        applyPanelAudioSettings();
        startTriggerServer();
        startSensorStack();
        startAlertWatcher();
    }

    // ==== Датчик TH05: BLE и локальный MJPEG ============================

    private void startSensorStack() {
        stopSensorStack();
        sensorState = new SensorState();
        tempServer = new TempCameraServer(config.mjpegPort(), sensorState);
        tempServer.start();
        if (!config.tuyaEnabled()) {
            sensorState.setStatus("Датчик выключен в настройках");
        } else if (!config.tuyaConfigured()) {
            sensorState.setStatus("Датчик: заполните ключи в настройках");
        } else {
            tuyaSensor = new TuyaBleSensor(this, config, sensorState);
            tuyaSensor.start();
        }
    }

    private void stopSensorStack() {
        TuyaBleSensor sensor = tuyaSensor;
        tuyaSensor = null;
        if (sensor != null) {
            sensor.stop();
        }
        TempCameraServer server = tempServer;
        tempServer = null;
        if (server != null) {
            server.stop();
        }
        sensorState = null;
    }

    /** Применяет настройки аудио панели (шумоподавление) в фоне. */
    private void applyPanelAudioSettings() {
        final boolean noiseReduce = config.panelNoiseReduce();
        final int channel = parseChannelId(config.audioChannel());
        executor.execute(() -> {
            IsapiClient current = client;
            if (current == null) {
                return;
            }
            try {
                current.setTwoWayAudioNoiseReduce(noiseReduce, channel);
            } catch (Exception e) {
                Log.w(TAG, "Шумоподавление панели: " + e.getMessage());
            }
        });
    }

    private static int parseChannelId(String value) {
        if (value != null) {
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException ignored) {
                // ниже вернём канал по умолчанию
            }
        }
        return 1;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_UNLOCK:
                    unlockAsync();
                    break;
                case ACTION_RING:
                    ring("intent");
                    break;
                case ACTION_RELOAD:
                    reloadConfig();
                    break;
                case ACTION_CLEAR_CALL:
                    clearCallNotification();
                    break;
                case ACTION_LAUNCH_WALL:
                    launchWall();
                    break;
                default:
                    break;
            }
            if (intent.getBooleanExtra(EXTRA_LAUNCH_WALL, false)) {
                main.postDelayed(this::launchWall, 3000);
            }
        }
        return START_STICKY;
    }

    private void reloadConfig() {
        config = new AppConfig(this);
        stopAlertWatcher();
        IsapiClient old = client;
        client = new IsapiClient(config.host(), config.isapiPort(), config.user(), config.password());
        if (old != null) {
            old.close();
        }
        applyPanelAudioSettings();
        startTriggerServer();
        startSensorStack();
        startAlertWatcher();
        updateServiceNotification("Настройки применены", linkStatus);
        CallBus.status("Настройки применены");
    }

    // ==== HTTP-триггер ===================================================

    private void startTriggerServer() {
        if (triggerServer != null) {
            triggerServer.stop();
            triggerServer = null;
        }
        if (!config.triggerEnabled()) {
            return;
        }
        TriggerServer server = new TriggerServer(new TriggerServer.Handler() {
            @Override
            public void onRing(String source) {
                ring(source);
            }

            @Override
            public void onUnlockRequested() {
                unlockAsync();
            }

            @Override
            public String status() {
                return buildStatus();
            }
        });
        server.start(config.triggerPort(), config.triggerToken());
        triggerServer = server;
    }

    private String buildStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("IpCameraIntercom\n")
                .append("host=").append(config.host()).append(":").append(config.isapiPort()).append("\n")
                .append("rtsp=").append(config.rtspUrl()).append("\n")
                .append("audioChannel=").append(config.audioChannel().isEmpty() ? "auto" : config.audioChannel())
                .append(", codec=").append(config.audioCodec().getSetting()).append("\n")
                .append("unlock=").append(config.unlockMode().getSetting()).append(", output=").append(config.outputId())
                .append(", pulse=").append(config.pulseMs()).append("ms\n")
                .append("alertStream=").append(config.alertStreamEnabled() ? "on" : "off").append("\n")
                .append("link=").append(linkStatus).append("\n");
        SensorState st = sensorState;
        if (st != null) {
            sb.append("mjpeg=http://127.0.0.1:").append(config.mjpegPort()).append("/temp.mjpg\n");
            sb.append(st.statusText());
        }
        return sb.toString();
    }

    // ==== Поток событий панели ==========================================

    private void startAlertWatcher() {
        if (!config.alertStreamEnabled()) {
            linkStatus = "Поток событий отключён";
            return;
        }
        alertRunning = true;
        IsapiClient watchClient = client;
        alertThread = new Thread(() -> watchLoop(watchClient), "intercom-alert");
        alertThread.setDaemon(true);
        alertThread.start();
    }

    private void watchLoop(IsapiClient watchClient) {
        long backoff = 3000;
        while (alertRunning && watchClient == client) {
            try {
                linkStatus = "Подключение к событиям…";
                watchClient.watchAlertStream(new IsapiClient.AlertListener() {
                    @Override
                    public void onAlert(String event) {
                        Log.i(TAG, "Событие панели: " + event);
                        ring("alertStream");
                    }

                    @Override
                    public void onConnected() {
                        linkStatus = "События панели подключены";
                        main.post(() -> updateServiceNotification("Домофон работает", linkStatus));
                    }
                });
                if (!alertRunning) {
                    break;
                }
                linkStatus = "Поток событий закрыт панелью";
            } catch (IOException e) {
                if (!alertRunning) {
                    break;
                }
                linkStatus = "Нет потока событий: " + e.getMessage();
                Log.w(TAG, linkStatus);
            }
            if (!alertRunning) {
                break;
            }
            main.post(() -> updateServiceNotification("Домофон работает", linkStatus));
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            backoff = Math.min(backoff * 2, 30000);
        }
    }

    private void stopAlertWatcher() {
        alertRunning = false;
        Thread thread = alertThread;
        alertThread = null;
        if (thread != null) {
            thread.interrupt();
        }
        IsapiClient current = client;
        if (current != null) {
            current.close();
        }
    }

    // ==== Звонок ========================================================

    private void ring(String source) {
        synchronized (ringLock) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastRingAt < 2500) {
                return;
            }
            lastRingAt = now;
        }
        Log.i(TAG, "Звонок: " + source);
        CallBus.ring(source);
        prefetchSnapshot();
        startRinging();
        main.post(() -> {
            // Если экран звонка реально показан, heads-up уведомление не нужно:
            // оно перекрывает заголовок и кнопки. Уведомление остаётся только
            // запасным путём — когда экран выключен, устройство заблокировано
            // или окно поверх других приложений поднять не удалось.
            boolean screenShown = canShowCallScreenNow() && launchCallActivity(source);
            if (screenShown) {
                updateServiceNotification("ЗВОНОК в дверь", source);
            } else {
                showCallNotification(source);
            }
        });
        main.removeCallbacks(clearCallRunnable);
        main.postDelayed(clearCallRunnable, 30_000);
    }

    /** Экран включён и не заблокирован — можно показать окно звонка без уведомления. */
    private boolean canShowCallScreenNow() {
        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        if (powerManager != null && !powerManager.isInteractive()) {
            return false;
        }
        KeyguardManager keyguard = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        return keyguard == null || !keyguard.isKeyguardLocked();
    }

    /**
     * Скачивает JPEG с панели одновременно со звонком: экран звонка возьмёт
     * готовый кадр из {@link CallSnapshot} и покажет лицо посетителя сразу,
     * не дожидаясь ни RTSP, ни отдельного HTTP-запроса из активности.
     */
    private void prefetchSnapshot() {
        if (snapshotExecutor.isShutdown()) {
            return;
        }
        final int channel = config.snapshotChannel();
        snapshotExecutor.execute(() -> {
            IsapiClient current = client;
            if (current == null) {
                current = new IsapiClient(config.host(), config.isapiPort(),
                        config.user(), config.password());
                client = current;
            }
            try {
                CallSnapshot.put(current.snapshot(channel));
                Log.i(TAG, "Снимок панели: подготовлен к звонку");
            } catch (Exception e) {
                Log.w(TAG, "Снимок панели: " + e.getMessage());
            }
        });
    }

    /** В фоновом режиме поднимает экран звонка поверх tinyCam (нужно «поверх окон»). */
    private boolean launchCallActivity(String source) {
        if (!config.backgroundMode()) {
            return false;
        }
        if (!Settings.canDrawOverlays(this)) {
            Log.i(TAG, "Звонок: нет разрешения «поверх других» — только уведомление");
            return false;
        }
        Intent intent = new Intent(this, MainActivity.class)
                .setAction(MainActivity.ACTION_RING)
                .putExtra(MainActivity.EXTRA_RING_SOURCE, source)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            startActivity(intent);
            Log.i(TAG, "Звонок: экран поднят поверх других приложений");
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Не удалось поднять экран звонка: " + e.getMessage());
            return false;
        }
    }

    /** После загрузки открывает приложение видеостены (например, tinyCam). */
    private void launchWall() {
        if (!config.backgroundMode() || !config.wallOnBoot()) {
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            Log.i(TAG, "Видеостена: нет разрешения «поверх других» — не запускаю");
            return;
        }
        String pkg = resolveWallPackage();
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) {
            Log.i(TAG, "Видеостена не найдена: " + pkg);
            return;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(launch);
            Log.i(TAG, "Открыл видеостену: " + pkg);
        } catch (RuntimeException e) {
            Log.w(TAG, "Не удалось открыть видеостену: " + e.getMessage());
        }
    }

    /** Настроенный пакет, а если его нет — tinyCam Pro или обычный. */
    private String resolveWallPackage() {
        String configured = config.wallPackage();
        if (isLaunchable(configured)) {
            return configured;
        }
        for (String candidate : new String[]{"com.alexvas.dvr.pro", "com.alexvas.dvr"}) {
            if (isLaunchable(candidate)) {
                return candidate;
            }
        }
        return configured;
    }

    private boolean isLaunchable(String pkg) {
        return pkg != null && !pkg.isEmpty()
                && getPackageManager().getLaunchIntentForPackage(pkg) != null;
    }

    private final Runnable clearCallRunnable = this::clearCallNotification;

    private void showCallNotification(String source) {
        Intent open = new Intent(this, MainActivity.class)
                .setAction(MainActivity.ACTION_RING)
                .putExtra(MainActivity.EXTRA_RING_SOURCE, source)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 42, open, flags);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_CALLS)
                .setSmallIcon(R.drawable.ic_doorbell)
                .setContentTitle("Звонок в дверь")
                .setContentText("Нажмите, чтобы ответить")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setAutoCancel(true)
                .setOngoing(false)
                .setContentIntent(pendingIntent)
                .setFullScreenIntent(pendingIntent, true)
                .build();
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(ID_NOTIFICATION_CALL, notification);
            callNotificationShown = true;
        }
        updateServiceNotification("ЗВОНОК в дверь", source);
    }

    private void clearCallNotification() {
        main.removeCallbacks(clearCallRunnable);
        stopRinging();
        if (callNotificationShown) {
            callNotificationShown = false;
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.cancel(ID_NOTIFICATION_CALL);
            }
        }
        // Уведомление могло не показываться (экран звонка уже на виду),
        // но событие окончания звонка нужно активности в любом случае.
        CallBus.ringEnded();
        updateServiceNotification("Домофон работает", linkStatus);
    }

    // ==== Мелодия вызова ================================================

    /** Запускает свою мелодию (или системный звонок), если она задана. */
    private void startRinging() {
        main.post(this::startRingingInternal);
    }

    private void stopRinging() {
        main.post(this::stopRingingInternal);
    }

    private void startRingingInternal() {
        stopRingingInternal();
        Uri uri = resolveRingtoneUri();
        if (uri == null) {
            return;
        }
        MediaPlayer player = new MediaPlayer();
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build());
        player.setLooping(true);
        player.setOnPreparedListener(mp -> {
            if (ringPlayer == mp) {
                mp.start();
            }
        });
        player.setOnErrorListener((mp, what, extra) -> {
            Log.w(TAG, "Мелодия вызова: ошибка " + what + "/" + extra);
            stopRingingInternal();
            return true;
        });
        try {
            player.setDataSource(this, uri);
        } catch (Exception e) {
            Log.w(TAG, "Не удалось открыть мелодию " + uri + ": " + e.getMessage());
            player.release();
            return;
        }
        ringPlayer = player;
        try {
            player.prepareAsync();
            Log.i(TAG, "Мелодия вызова: " + uri);
        } catch (RuntimeException e) {
            Log.w(TAG, "Не удалось воспроизвести мелодию: " + e.getMessage());
            stopRingingInternal();
        }
    }

    private void stopRingingInternal() {
        MediaPlayer player = ringPlayer;
        ringPlayer = null;
        if (player == null) {
            return;
        }
        Log.i(TAG, "Мелодия вызова остановлена");
        try {
            player.stop();
        } catch (RuntimeException ignored) {
            // ещё не успела стартовать или уже остановлена
        }
        player.release();
    }

    private Uri resolveRingtoneUri() {
        String configured = config.ringtoneUri();
        if (configured != null && !configured.isEmpty()) {
            return Uri.parse(configured);
        }
        Uri fallback = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
        if (fallback == null) {
            fallback = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        }
        return fallback;
    }

    // ==== Замок =========================================================

    private void unlockAsync() {
        final IsapiClient unlockClient = client;
        final UnlockMode mode = config.unlockMode();
        final int outputId = config.outputId();
        final int pulseMs = config.pulseMs();
        executor.execute(() -> {
            CallBus.status("Открываю замок…");
            try {
                unlockClient.unlock(mode, outputId, pulseMs);
                Log.i(TAG, "Замок открыт");
                CallBus.unlockResult(true, "Замок открыт");
            } catch (Exception e) {
                Log.e(TAG, "Ошибка открытия замка", e);
                CallBus.unlockResult(false, "Замок: " + e.getMessage());
            }
        });
    }

    // ==== Уведомления ===================================================

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        NotificationChannel service = new NotificationChannel(CHANNEL_SERVICE, "Служба домофона",
                NotificationManager.IMPORTANCE_LOW);
        service.setDescription("Постоянное уведомление о работе домофона");
        manager.createNotificationChannel(service);

        NotificationChannel calls = new NotificationChannel(CHANNEL_CALLS, "Звонки в дверь",
                NotificationManager.IMPORTANCE_HIGH);
        calls.setDescription("Вызовы с панели");
        calls.setSound(null, null);
        calls.enableVibration(true);
        manager.createNotificationChannel(calls);
    }

    private Notification buildServiceNotification(String title, String text) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(this, 41, open, flags);
        return new NotificationCompat.Builder(this, CHANNEL_SERVICE)
                .setSmallIcon(R.drawable.ic_doorbell)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setShowWhen(false)
                .build();
    }

    private void updateServiceNotification(String title, String text) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        manager.notify(ID_NOTIFICATION_SERVICE, buildServiceNotification(title, text));
    }

    /** Вызывается из активности, когда пользователь ответил или отклонил звонок. */
    public static void clearCall(Context context) {
        if (context == null) {
            return;
        }
        Intent intent = new Intent(context, IntercomService.class).setAction(ACTION_CLEAR_CALL);
        ContextCompat.startForegroundService(context, intent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        alertRunning = false;
        stopRingingInternal();
        stopSensorStack();
        main.removeCallbacksAndMessages(null);
        Thread thread = alertThread;
        if (thread != null) {
            thread.interrupt();
        }
        IsapiClient current = client;
        if (current != null) {
            current.close();
        }
        if (triggerServer != null) {
            triggerServer.stop();
            triggerServer = null;
        }
        executor.shutdownNow();
        snapshotExecutor.shutdownNow();
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(ID_NOTIFICATION_CALL);
        }
        stopForeground(true);
        super.onDestroy();
    }
}
