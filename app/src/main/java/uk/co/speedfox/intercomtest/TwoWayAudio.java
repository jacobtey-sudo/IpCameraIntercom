package uk.co.speedfox.intercomtest;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

/**
 * Двусторонний звук через ISAPI /TwoWayAudio.
 *
 * Отправка: AudioRecord → PCM16 → G.711/PCM → PUT /audioData.
 * Приём: GET /audioData → G.711/PCM → AudioTrack.
 *
 * Режим полудуплексный (как раньше): пока нажата кнопка «Говорить»,
 * динамик приглушается, чтобы не было акустической обратной связи.
 */
public final class TwoWayAudio {

    private static final String TAG = "TwoWayAudio";
    private static final int SAMPLE_RATE = 8000;
    private static final int FRAME_BYTES = 320; // 20 мс PCM16, 160 сэмплов

    public interface Callback {
        void onStarted(AudioCodec codec, String channelId);

        void onError(String message);

        void onStopped();
    }

    private final IsapiClient client;
    private final String preferredChannelId;
    private final AudioCodec preferredCodec;
    private final Callback callback;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager audioManager;

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        // При потере фокуса просто продолжаем: домофон важнее.
    };

    private volatile boolean running;
    private volatile boolean talking;
    private volatile boolean speakerMuted;
    private volatile boolean duplex;
    private volatile boolean rampActive;
    private long rampStart;
    private float lastLoggedVolume = -1f;
    private volatile boolean started;
    private volatile boolean stopNotified;

    private static final long DUPLEX_RAMP_MS = 2000;

    private AudioRecord record;
    private AudioTrack track;
    private AcousticEchoCanceler echoCanceler;
    private NoiseSuppressor noiseSuppressor;
    private AutomaticGainControl gainControl;
    private final MicNoiseFilter micFilter = new MicNoiseFilter();
    private final short[] filteredPcm = new short[FRAME_BYTES / 2];
    private final EchoCanceller echoCanceller = new EchoCanceller();
    private final short[] micShorts = new short[FRAME_BYTES / 2];
    private final short[] refShorts = new short[1024];
    private volatile IsapiClient.AudioSocket sendSocket;
    private volatile IsapiClient.AudioSocket receiveSocket;
    private Thread startThread;
    private Thread sendThread;
    private Thread receiveThread;
    private int previousAudioMode = AudioManager.MODE_NORMAL;
    private boolean previousSpeakerphone;
    private int previousMusicVolume = -1;

    private volatile AudioCodec activeCodec = AudioCodec.G711U;
    private volatile String activeChannel;

    public TwoWayAudio(Context context, IsapiClient client, String preferredChannelId, AudioCodec preferredCodec,
                       Callback callback) {
        this.client = client;
        this.preferredChannelId = preferredChannelId == null ? "" : preferredChannelId;
        this.preferredCodec = preferredCodec == null ? AudioCodec.AUTO : preferredCodec;
        this.callback = callback;
        this.audioManager = (AudioManager) context.getApplicationContext()
                .getSystemService(Context.AUDIO_SERVICE);
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        started = false;
        stopNotified = false;
        startThread = new Thread(this::startInternal, "intercom-audio-start");
        startThread.start();
    }

    private void startInternal() {
        try {
            IsapiClient.AudioChannel channel = client.resolveAudioChannel(preferredChannelId);
            AudioCodec codec = preferredCodec;
            if (codec == AudioCodec.AUTO) {
                codec = channel.codec != null ? channel.codec : AudioCodec.G711U;
            }
            activeChannel = channel.id;
            activeCodec = codec;

            Log.d(TAG, "Канал " + channel.id + ", кодек " + codec);
            client.openAudioChannel(channel.id);
            if (!running) {
                client.closeAudioChannel(channel.id);
                return;
            }

            sendSocket = client.openAudioSend(channel.id);
            receiveSocket = client.openAudioReceive(channel.id);
            initAudio();

            if (!running) {
                releaseAudio();
                return;
            }

            started = true;
            main.post(() -> callback.onStarted(activeCodec, activeChannel));

            sendThread = new Thread(this::sendLoop, "intercom-audio-send");
            receiveThread = new Thread(this::receiveLoop, "intercom-audio-receive");
            sendThread.start();
            receiveThread.start();
        } catch (Exception e) {
            Log.e(TAG, "Ошибка запуска звука", e);
            fail("Звук: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private synchronized void initAudio() {
        int minRecord = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int recordBuffer = Math.max(minRecord, FRAME_BYTES * 4);

        AudioFormat recordFormat = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();

        // VOICE_COMMUNICATION — источник, рассчитанный на VoIP: обычно тише
        // и чище, чем MIC, к нему применяются системные AEC/NS, если они есть.
        record = buildRecord(recordFormat, recordBuffer, MediaRecorder.AudioSource.VOICE_COMMUNICATION);
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "VOICE_COMMUNICATION недоступен, пробуем MIC");
            record.release();
            record = buildRecord(recordFormat, recordBuffer, MediaRecorder.AudioSource.MIC);
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IllegalStateException("микрофон недоступен");
        }

        boolean aecAvailable = AcousticEchoCanceler.isAvailable();
        boolean nsAvailable = NoiseSuppressor.isAvailable();
        boolean agcAvailable = AutomaticGainControl.isAvailable();
        Log.i(TAG, "эффекты: AEC=" + aecAvailable + " NS=" + nsAvailable + " AGC=" + agcAvailable);
        if (aecAvailable) {
            echoCanceler = AcousticEchoCanceler.create(record.getAudioSessionId());
            if (echoCanceler != null) {
                echoCanceler.setEnabled(true);
            }
        }
        if (nsAvailable) {
            noiseSuppressor = NoiseSuppressor.create(record.getAudioSessionId());
            if (noiseSuppressor != null) {
                noiseSuppressor.setEnabled(true);
            }
        }
        if (agcAvailable) {
            // AGC «разгоняет» уличный шум до уровня речи; для домофона это вредно.
            gainControl = AutomaticGainControl.create(record.getAudioSessionId());
            if (gainControl != null) {
                gainControl.setEnabled(false);
            }
        }

        int minTrack = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int trackBuffer = Math.max(minTrack, FRAME_BYTES * 4);
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        track = buildTrack(attributes, trackBuffer);
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            track.release();
            attributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            track = buildTrack(attributes, trackBuffer);
        }
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            throw new IllegalStateException("динамик недоступен");
        }

        previousAudioMode = audioManager.getMode();
        previousSpeakerphone = audioManager.isSpeakerphoneOn();
        // Не переводим устройство в режим звонка: на планшетах без телефонии
        // это уводит звук на несуществующий earpiece. Играем как медиа.
        audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);

        // На этом устройстве STREAM_MUSIC на средних ступенях даёт −26 дБ (почти тишина).
        // На время звонка поднимаем громкость до максимума, после — возвращаем.
        try {
            int maxMusic = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            previousMusicVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (previousMusicVolume < maxMusic) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxMusic, 0);
                Log.i(TAG, "громкость музыки: " + previousMusicVolume + " -> " + maxMusic);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "не удалось поднять громкость: " + e.getMessage());
        }

        record.startRecording();
        track.play();
        applyVolume();
        Log.i(TAG, "аудио: mode=" + audioManager.getMode()
                + " speakerphone=" + audioManager.isSpeakerphoneOn()
                + " громкость music=" + audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                + "/" + audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                + " voiceCall=" + audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                + " recState=" + record.getRecordingState()
                + " trackState=" + track.getPlayState());
    }

    private void sendLoop() {
        byte[] pcm = new byte[FRAME_BYTES];
        byte[] encoded = new byte[FRAME_BYTES];
        long nextFrame = System.nanoTime();
        long sent = 0;
        long lastLog = 0;
        long lastMicLog = 0;
        try {
            while (running) {
                IsapiClient.AudioSocket socket = sendSocket;
                if (socket == null) {
                    break;
                }
                int read = record.read(pcm, 0, pcm.length);
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_DEAD_OBJECT) {
                        throw new IOException("AudioRecord умер");
                    }
                    continue;
                }
                int length;
                if (talking) {
                    // В дуплексе сначала давим эхо собственного динамика,
                    // потом чистим шум и ограничиваем уровень.
                    if (duplex) {
                        int samples = read / 2;
                        bytesToShorts(pcm, samples, micShorts);
                        echoCanceller.cancel(micShorts, samples);
                        shortsToBytes(micShorts, samples, pcm);
                    }
                    micFilter.process(pcm, read, filteredPcm);
                    length = G711.encode(activeCodec, pcm, read, encoded);
                    long micNow = System.currentTimeMillis();
                    if (micNow - lastMicLog >= 1000) {
                        Log.i(TAG, "микрофон: peak=" + micFilter.lastPeak
                                + " rms=" + micFilter.lastRms
                                + " floor=" + micFilter.noiseFloor()
                                + " gain=" + micFilter.gainPercent() + "%"
                                + (duplex ? " erle=" + echoCanceller.lastErleDb() + "dB" : ""));
                        lastMicLog = micNow;
                    }
                } else {
                    // Полудуплекс: вне разговора отправляем тишину, чтобы
                    // гость не слышал сам себя и поток не закрывался по таймауту.
                    length = G711.encodedSize(activeCodec, read / 2);
                    Arrays.fill(encoded, 0, length, G711.silence(activeCodec));
                }
                socket.output.write(encoded, 0, length);
                socket.output.flush();
                sent += length;
                long logNow = System.currentTimeMillis();
                if (logNow - lastLog >= 3000) {
                    Log.i(TAG, "отправлено звука: " + sent + " байт, talking=" + talking);
                    lastLog = logNow;
                }

                // Держим темп 8 кГц: 16 байт PCM16 = 1 мс.
                long frameNanos = (read / 16L) * 1_000_000L;
                nextFrame += frameNanos;
                long now = System.nanoTime();
                if (nextFrame < now - 200_000_000L) {
                    nextFrame = now; // отстали больше чем на 200 мс — не копим задержку
                } else if (nextFrame > now) {
                    LockSupport.parkNanos(nextFrame - now);
                }
            }
        } catch (IOException | RuntimeException e) {
            if (running) {
                Log.w(TAG, "Отправка звука остановлена: " + e);
                fail("Отправка звука: " + e.getMessage());
            }
        } finally {
            closeQuietly(sendSocket);
        }
    }

    private void receiveLoop() {
        byte[] buffer = new byte[1024];
        short[] pcm = new short[2048];
        long received = 0;
        long lastLog = 0;
        try {
            while (running) {
                IsapiClient.AudioSocket socket = receiveSocket;
                if (socket == null) {
                    break;
                }
                int read = socket.input.read(buffer);
                if (read < 0) {
                    throw new IOException("поток приёма закрыт");
                }
                received += read;
                long logNow = System.currentTimeMillis();
                if (lastLog == 0 || logNow - lastLog >= 2000) {
                    Log.i(TAG, "принято звука: " + received + " байт");
                    lastLog = logNow;
                }
                if (activeCodec == AudioCodec.PCM16) {
                    track.write(buffer, 0, read);
                    int samples = read / 2;
                    if (samples <= refShorts.length) {
                        bytesToShorts(buffer, samples, refShorts);
                        echoCanceller.pushReference(refShorts, samples);
                    }
                } else {
                    int samples = G711.decode(activeCodec, buffer, read, pcm);
                    track.write(pcm, 0, samples);
                    echoCanceller.pushReference(pcm, samples);
                }
            }
        } catch (IOException | RuntimeException e) {
            if (running) {
                Log.w(TAG, "Приём звука остановлен: " + e);
                fail("Приём звука: " + e.getMessage());
            }
        } finally {
            closeQuietly(receiveSocket);
        }
    }

    /** Полудуплекс: на время разговора глушим динамик. */
    public void setTalking(boolean value) {
        talking = value;
        if (value) {
            // Не даём прозвучать накопившемуся в буфере динамика: во время разговора
            // он всё равно заглушён, а после отпускания пойдёт свежий звук.
            AudioTrack player = track;
            if (player != null) {
                try {
                    player.flush();
                } catch (IllegalStateException ignored) {
                    // трек уже освобождён
                }
            }
            if (duplex) {
                startDuplexRamp();
            }
        } else {
            stopDuplexRamp();
        }
        applyVolume();
    }

    public void setSpeakerMuted(boolean value) {
        speakerMuted = value;
        applyVolume();
    }

    /**
     * Полный дуплекс (эксперимент): динамик не глушится во время передачи,
     * а из микрофона вычитается эхо программным компенсатором.
     */
    public void setDuplex(boolean value) {
        duplex = value;
        if (!value) {
            stopDuplexRamp();
        }
        Log.i(TAG, "полный дуплекс: " + (value ? "вкл" : "выкл"));
        applyVolume();
    }

    /**
     * Плавно поднимаем громкость в начале передачи: эхокомпенсатору нужно
     * время на сходимость, иначе первые секунды дуплекса «заводятся».
     */
    private void startDuplexRamp() {
        rampStart = SystemClock.elapsedRealtime();
        rampActive = true;
        main.removeCallbacks(duplexRamp);
        main.post(duplexRamp);
    }

    private void stopDuplexRamp() {
        rampActive = false;
        main.removeCallbacks(duplexRamp);
    }

    private final Runnable duplexRamp = new Runnable() {
        @Override
        public void run() {
            applyVolume();
            if (rampActive && SystemClock.elapsedRealtime() - rampStart < DUPLEX_RAMP_MS) {
                main.postDelayed(this, 100);
            } else {
                rampActive = false;
            }
        }
    };

    private float duplexVolume() {
        if (!rampActive) {
            return 1f;
        }
        float t = (SystemClock.elapsedRealtime() - rampStart) / (float) DUPLEX_RAMP_MS;
        return t <= 0f ? 0f : (t >= 1f ? 1f : t);
    }

    private void applyVolume() {
        AudioTrack player = track;
        if (player == null) {
            return;
        }
        float volume;
        if (speakerMuted) {
            volume = 0f;
        } else if (talking && !duplex) {
            volume = 0f;
        } else if (talking) {
            volume = duplexVolume();
        } else {
            volume = 1f;
        }
        if (Math.abs(volume - lastLoggedVolume) > 0.02f) {
            lastLoggedVolume = volume;
            Log.i(TAG, "громкость динамика: " + volume
                    + " (говорим=" + talking + ", дуплекс=" + duplex + ")");
        }
        try {
            player.setVolume(volume);
        } catch (IllegalStateException ignored) {
            // трек уже освобождён
        }
    }

    public boolean isRunning() {
        return running;
    }

    public AudioCodec getActiveCodec() {
        return activeCodec;
    }

    public synchronized void stop() {
        if (!running && startThread == null) {
            return;
        }
        running = false;
        closeQuietly(sendSocket);
        closeQuietly(receiveSocket);

        join(startThread, 800);
        join(sendThread, 400);
        join(receiveThread, 400);
        startThread = null;
        sendThread = null;
        receiveThread = null;

        // Потоки уже вышли — теперь поля можно безопасно обнулить (раньше это
        // делалось до join и давало гонку/NullPointerException при завершении).
        closeQuietly(sendSocket);
        closeQuietly(receiveSocket);
        sendSocket = null;
        receiveSocket = null;

        releaseAudio();
        String channel = activeChannel;
        if (channel != null) {
            Thread closer = new Thread(() -> client.closeAudioChannel(channel), "intercom-audio-close");
            closer.setDaemon(true);
            closer.start();
        }
        if (started && !stopNotified) {
            stopNotified = true;
            main.post(callback::onStopped);
        }
        started = false;
    }

    private void fail(String message) {
        if (!running) {
            return;
        }
        running = false;
        closeQuietly(sendSocket);
        closeQuietly(receiveSocket);
        releaseAudio();
        main.post(() -> {
            callback.onError(message);
            if (!stopNotified) {
                stopNotified = true;
                callback.onStopped();
            }
        });
    }

    private synchronized void releaseAudio() {
        stopDuplexRamp();
        try {
            if (record != null) {
                try {
                    record.stop();
                } catch (IllegalStateException ignored) {
                    // уже остановлен
                }
                record.release();
                record = null;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Не удалось освободить AudioRecord", e);
        }
        try {
            if (track != null) {
                try {
                    track.stop();
                } catch (IllegalStateException ignored) {
                    // уже остановлен
                }
                track.release();
                track = null;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Не удалось освободить AudioTrack", e);
        }
        if (echoCanceler != null) {
            echoCanceler.release();
            echoCanceler = null;
        }
        if (noiseSuppressor != null) {
            noiseSuppressor.release();
            noiseSuppressor = null;
        }
        if (gainControl != null) {
            gainControl.release();
            gainControl = null;
        }
        try {
            audioManager.abandonAudioFocus(focusListener);
            audioManager.setSpeakerphoneOn(previousSpeakerphone);
            audioManager.setMode(previousAudioMode);
            if (previousMusicVolume >= 0) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, previousMusicVolume, 0);
                previousMusicVolume = -1;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Не удалось вернуть аудиорежим", e);
        }
    }

    /**
     * Программный шумодав для микрофона: обрезает низкочастотный гул,
     * приглушает постоянный шум в паузах и не даёт сигналу перегружаться.
     * Системных AEC/NS на этом планшете нет, поэтому обработка своя.
     */
    private static final class MicNoiseFilter {

        private static final float HPF_ALPHA = 0.91f; // срез ~125 Гц при 8 кГц
        private static final float CLOSED_GAIN = 0.25f; // −12 дБ в паузах

        private float lastIn;
        private float lastOut;
        private float noiseFloor = 300f;
        private float gain = 1f;
        private boolean open;

        int lastPeak;
        int lastRms;

        void process(byte[] pcm, int bytes, short[] scratch) {
            int samples = bytes / 2;
            if (samples <= 0) {
                return;
            }
            double sumSq = 0;
            int peak = 0;
            for (int i = 0; i < samples; i++) {
                short x = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
                float y = HPF_ALPHA * (lastOut + x - lastIn);
                lastIn = x;
                lastOut = y;
                int v = Math.round(y);
                if (v > 32767) {
                    v = 32767;
                } else if (v < -32768) {
                    v = -32768;
                }
                scratch[i] = (short) v;
                sumSq += (double) v * v;
                int amplitude = Math.abs(v);
                if (amplitude > peak) {
                    peak = amplitude;
                }
            }

            float rms = (float) Math.sqrt(sumSq / samples);
            lastPeak = peak;
            lastRms = Math.round(rms);

            // Медленно следим за уровнем шума: вниз быстро, вверх осторожно,
            // чтобы речь не поднимала оценку шума.
            if (rms < noiseFloor) {
                noiseFloor += (rms - noiseFloor) * 0.08f;
            } else {
                noiseFloor += (rms - noiseFloor) * 0.002f;
            }
            if (noiseFloor < 80f) {
                noiseFloor = 80f;
            } else if (noiseFloor > 8000f) {
                noiseFloor = 8000f;
            }

            // Гистерезис, чтобы затвор не «дребезжал» на границе.
            float openThreshold = Math.max(noiseFloor * 1.8f, 350f);
            float closeThreshold = Math.max(noiseFloor * 1.2f, 220f);
            if (!open && rms > openThreshold) {
                open = true;
            } else if (open && rms < closeThreshold) {
                open = false;
            }
            float target = open ? 1f : CLOSED_GAIN;
            float rate = target > gain ? 0.35f : 0.06f;
            gain += (target - gain) * rate;

            // Лимитер: не пропускаем перегруз даже после усиления.
            int afterGate = Math.round(peak * gain);
            float limit = afterGate > 26000 ? 26000f / afterGate : 1f;
            float total = gain * limit;
            for (int i = 0; i < samples; i++) {
                int v = Math.round(scratch[i] * total);
                if (v > 32767) {
                    v = 32767;
                } else if (v < -32768) {
                    v = -32768;
                }
                pcm[i * 2] = (byte) v;
                pcm[i * 2 + 1] = (byte) (v >> 8);
            }
        }

        int noiseFloor() {
            return Math.round(noiseFloor);
        }

        int gainPercent() {
            return Math.round(gain * 100);
        }
    }

    private static void bytesToShorts(byte[] src, int samples, short[] dst) {
        for (int i = 0; i < samples; i++) {
            dst[i] = (short) ((src[i * 2] & 0xFF) | (src[i * 2 + 1] << 8));
        }
    }

    private static void shortsToBytes(short[] src, int samples, byte[] dst) {
        for (int i = 0; i < samples; i++) {
            dst[i * 2] = (byte) (src[i] & 0xFF);
            dst[i * 2 + 1] = (byte) (src[i] >> 8);
        }
    }

    private static AudioTrack buildTrack(AudioAttributes attributes, int bufferSize) {
        AudioTrack.Builder builder = new AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        }
        return builder.build();
    }

    @SuppressLint("MissingPermission")
    private static AudioRecord buildRecord(AudioFormat format, int bufferSize, int source) {
        return new AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .build();
    }

    private static void join(Thread thread, long millis) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(IsapiClient.AudioSocket socket) {
        if (socket != null) {
            socket.close();
        }
    }
}
