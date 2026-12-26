package uk.co.speedfox.intercomtest;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Локальный HTTP/MJPEG-сервер для видеостены tinyCam (камера типа Generic).
 *
 *   http://127.0.0.1:8091/temp.mjpg  — MJPEG-поток 320×240, 2 кадра/с
 *   http://127.0.0.1:8091/temp.jpg   — одиночный JPEG
 *   http://127.0.0.1:8091/status     — текст: показания, статус BLE, сырые DP
 *
 * Слушает только loopback. Плитка рисуется на Canvas из {@link SensorState}.
 */
public final class TempCameraServer {

    private static final String TAG = "TempCameraServer";

    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;
    private static final long FRAME_INTERVAL_MS = 500;
    private static final String BOUNDARY = "ipcamboundary";

    private final int port;
    private final SensorState state;

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private Thread frameThread;
    private ExecutorService clients;

    private final Object frameLock = new Object();
    private byte[] latestFrame;
    private long frameSeq;

    private Bitmap bitmap;
    private Canvas canvas;
    private Paint paint;
    private LinearGradient background;

    // Публикация показаний на плитке и короткая анимация при изменении:
    // tinyCam видит анимацию как движение и отправляет кадр в Telegram.
    private static final long PULSE_MS = 3000;
    private static final long MIN_PUBLISH_INTERVAL_MS = 30_000;
    private static final float TEMP_THRESHOLD_C = 0.5f;
    private static final int HUM_THRESHOLD = 3;

    private boolean havePublished;
    private boolean pubHasTemp;
    private float pubTemp;
    private boolean pubHasHum;
    private int pubHum;
    private boolean pubHasBat;
    private int pubBat;
    private long pubChangedAtMs;
    private long lastPublishMs;
    private long pulseStartMs = -1;
    private long pulseEndMs = -1;
    private volatile SensorState.Snapshot displaySnapshot;

    private final Set<Socket> activeSockets =
            ConcurrentHashMap.newKeySet();

    public TempCameraServer(int port, SensorState state) {
        this.port = port;
        this.state = state;
    }

    public synchronized boolean start() {
        if (running) {
            return true;
        }
        try {
            ServerSocket socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            serverSocket = socket;
        } catch (IOException e) {
            Log.e(TAG, "Не удалось открыть MJPEG-порт " + port + ": " + e.getMessage());
            serverSocket = null;
            return false;
        }
        running = true;
        clients = Executors.newCachedThreadPool();
        frameThread = new Thread(this::frameLoop, "temp-mjpeg-frames");
        frameThread.setDaemon(true);
        frameThread.start();
        acceptThread = new Thread(this::acceptLoop, "temp-mjpeg-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "MJPEG-сервер запущен: http://127.0.0.1:" + port + "/temp.mjpg");
        return true;
    }

    public synchronized void stop() {
        if (!running && serverSocket == null) {
            return;
        }
        running = false;
        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
                // уже закрыт
            }
        }
        Thread ft = frameThread;
        frameThread = null;
        if (ft != null) {
            ft.interrupt();
        }
        synchronized (frameLock) {
            frameLock.notifyAll();
        }
        for (Socket s : activeSockets) {
            try {
                s.close();
            } catch (IOException ignored) {
                // клиент уже отключился
            }
        }
        activeSockets.clear();
        ExecutorService pool = clients;
        clients = null;
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    private void acceptLoop() {
        while (running) {
            Socket socket;
            try {
                ServerSocket ss = serverSocket;
                if (ss == null) {
                    break;
                }
                socket = ss.accept();
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "accept: " + e.getMessage());
                }
                continue;
            }
            if (!running) {
                closeQuietly(socket);
                break;
            }
            activeSockets.add(socket);
            ExecutorService pool = clients;
            if (pool == null) {
                activeSockets.remove(socket);
                closeQuietly(socket);
                break;
            }
            try {
                pool.execute(() -> handleClient(socket));
            } catch (RuntimeException e) {
                activeSockets.remove(socket);
                closeQuietly(socket);
            }
        }
    }

    private void frameLoop() {
        while (running) {
            long started = SystemClock.elapsedRealtime();
            long now = System.currentTimeMillis();
            SensorState.Snapshot live = state.snapshot();
            if (!havePublished) {
                if (live.hasTemperature && live.hasHumidity) {
                    pubHasTemp = true;
                    pubTemp = live.temperatureC;
                    pubHasHum = true;
                    pubHum = live.humidity;
                    pubHasBat = live.hasBattery;
                    pubBat = live.battery;
                    pubChangedAtMs = live.changedAtMs > 0 ? live.changedAtMs : now;
                    lastPublishMs = now;
                    havePublished = true;
                }
            } else {
                if (!pubHasBat && live.hasBattery) {
                    pubHasBat = true;
                    pubBat = live.battery;
                }
                boolean meaningful = false;
                if (live.hasTemperature
                        && Math.abs(live.temperatureC - pubTemp) >= TEMP_THRESHOLD_C) {
                    meaningful = true;
                }
                if (live.hasHumidity
                        && Math.abs(live.humidity - pubHum) >= HUM_THRESHOLD) {
                    meaningful = true;
                }
                if (live.hasBattery && pubHasBat && live.battery != pubBat) {
                    meaningful = true;
                }
                if (meaningful && now - lastPublishMs >= MIN_PUBLISH_INTERVAL_MS) {
                    pubHasTemp = live.hasTemperature;
                    pubTemp = live.temperatureC;
                    pubHasHum = live.hasHumidity;
                    pubHum = live.humidity;
                    if (live.hasBattery) {
                        pubHasBat = true;
                        pubBat = live.battery;
                    }
                    pubChangedAtMs = now;
                    lastPublishMs = now;
                    pulseStartMs = now;
                    pulseEndMs = now + PULSE_MS;
                }
            }
            float pulse = -1f;
            if (pulseStartMs > 0 && now < pulseEndMs) {
                pulse = Math.min(1f, Math.max(0f,
                        (float) (now - pulseStartMs) / (float) PULSE_MS));
            } else if (pulseStartMs > 0) {
                pulseStartMs = -1;
                pulseEndMs = -1;
            }
            SensorState.Snapshot display;
            if (havePublished) {
                display = new SensorState.Snapshot(
                        pubHasTemp, pubTemp, pubHasHum, pubHum,
                        pubHasBat, pubBat, live.status, live.updatedAtMs,
                        pubChangedAtMs, live.rawDps);
            } else {
                display = live;
            }
            displaySnapshot = display;
            byte[] jpeg = render(display, now, pulse);
            synchronized (frameLock) {
                latestFrame = jpeg;
                frameSeq++;
                frameLock.notifyAll();
            }
            long elapsed = SystemClock.elapsedRealtime() - started;
            long delay = FRAME_INTERVAL_MS - elapsed;
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
        synchronized (frameLock) {
            frameLock.notifyAll();
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(5000);
            socket.setTcpNoDelay(true);
            String firstLine = readRequestLine(socket.getInputStream());
            if (firstLine == null || firstLine.isEmpty()) {
                return;
            }
            String[] parts = firstLine.trim().split("\\s+");
            if (parts.length < 2) {
                sendError(socket.getOutputStream(), 400, "Bad Request");
                return;
            }
            String method = parts[0];
            String path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) {
                path = path.substring(0, q);
            }
            OutputStream out = socket.getOutputStream();
            boolean get = "GET".equals(method);
            if (get && ("/temp.mjpg".equals(path) || "/temp.mjpeg".equals(path))) {
                streamMjpeg(out);
            } else if (get && ("/temp.jpg".equals(path) || "/snapshot.jpg".equals(path) || "/snapshot".equals(path))) {
                SensorState.Snapshot snap = displaySnapshot;
                if (snap == null) {
                    snap = state.snapshot();
                }
                sendJpeg(out, render(snap, System.currentTimeMillis(), -1f));
            } else if (get && "/status".equals(path)) {
                sendText(out, 200, "OK", "text/plain; charset=utf-8", state.statusText());
            } else if (get && ("/".equals(path) || "/index.html".equals(path))) {
                sendText(out, 200, "OK", "text/plain; charset=utf-8",
                        "TH05 MJPEG:\nhttp://127.0.0.1:" + port + "/temp.mjpg\n\n" + state.statusText());
            } else {
                sendError(out, 404, "Not Found");
            }
        } catch (IOException e) {
            // клиент отключился или таймаут чтения запроса
        } catch (RuntimeException e) {
            Log.w(TAG, "Ошибка обработки HTTP-клиента: " + e.getMessage());
        } finally {
            activeSockets.remove(socket);
            closeQuietly(socket);
        }
    }

    private static String readRequestLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while (buf.size() < 8192 && (b = in.read()) != -1) {
            buf.write(b);
            if (b == '\n') {
                byte[] cur = buf.toByteArray();
                int n = cur.length;
                if (n >= 2 && cur[n - 2] == '\n') {
                    break;
                }
                if (n >= 4 && cur[n - 4] == '\r' && cur[n - 3] == '\n'
                        && cur[n - 2] == '\r' && cur[n - 1] == '\n') {
                    break;
                }
                // Если это конец только первой строки, а заголовков нет —
                // всё равно дождёмся пустой строки, но не зависнем из-за таймаута.
            }
        }
        String text = new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
        int nl = text.indexOf('\n');
        return nl >= 0 ? text.substring(0, nl).trim() : text.trim();
    }

    private void streamMjpeg(OutputStream out) throws IOException {
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: multipart/x-mixed-replace; boundary=" + BOUNDARY + "\r\n"
                + "Cache-Control: no-cache, no-store, must-revalidate\r\n"
                + "Pragma: no-cache\r\n"
                + "Expires: 0\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        long lastSeq = -1;
        byte[] crlf = "\r\n".getBytes(StandardCharsets.ISO_8859_1);
        while (running) {
            byte[] jpeg;
            long seq;
            synchronized (frameLock) {
                while (running && frameSeq == lastSeq) {
                    try {
                        frameLock.wait(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (!running) {
                    break;
                }
                jpeg = latestFrame;
                seq = frameSeq;
                lastSeq = seq;
            }
            if (jpeg == null) {
                continue;
            }
            String part = "--" + BOUNDARY + "\r\n"
                    + "Content-Type: image/jpeg\r\n"
                    + "Content-Length: " + jpeg.length + "\r\n\r\n";
            out.write(part.getBytes(StandardCharsets.ISO_8859_1));
            out.write(jpeg);
            out.write(crlf);
            out.flush();
        }
    }

    private static void sendJpeg(OutputStream out, byte[] jpeg) throws IOException {
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: image/jpeg\r\n"
                + "Content-Length: " + jpeg.length + "\r\n"
                + "Cache-Control: no-cache, no-store, must-revalidate\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.ISO_8859_1));
        out.write(jpeg);
        out.flush();
    }

    private static void sendText(OutputStream out, int code, String reason, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-cache, no-store, must-revalidate\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    private static void sendError(OutputStream out, int code, String reason) throws IOException {
        sendText(out, code, reason, "text/plain; charset=utf-8", reason + "\n");
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // уже закрыт
        }
    }

    // ==== Отрисовка плитки 320×240 ======================================

    private synchronized byte[] render(SensorState.Snapshot s, long nowMs, float pulse) {
        if (bitmap == null) {
            bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            canvas = new Canvas(bitmap);
            paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            background = new LinearGradient(0, 0, 0, HEIGHT,
                    0xFF122231, 0xFF081119, Shader.TileMode.CLAMP);
        }
        paint.setShader(background);
        canvas.drawRect(0, 0, WIDTH, HEIGHT, paint);
        paint.setShader(null);
        if (pulse >= 0f) {
            // Движущаяся светлая полоса: гарантирует срабатывание детектора движения tinyCam.
            float bandH = 30f;
            float y = 30f + (HEIGHT - 90f) * pulse;
            paint.setColor(0x66FFD180);
            canvas.drawRect(0f, y, WIDTH, y + bandH, paint);
        }

        // Заголовок и заряд батареи.
        paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        paint.setTextAlign(Paint.Align.LEFT);
        paint.setTextSize(13f);
        paint.setColor(0xFF8AA4B8);
        canvas.drawText("ДАТЧИК TH05", 14f, 22f, paint);

        if (s.hasBattery) {
            paint.setTextAlign(Paint.Align.RIGHT);
            paint.setColor(s.battery <= 20 ? 0xFFEF5350 : 0xFF8AA4B8);
            canvas.drawText("БАТ " + s.battery + "%", WIDTH - 14f, 22f, paint);
        }

        // Температура: крупно по центру, с автоподбором ширины.
        String tempText = s.hasTemperature
                ? String.format(Locale.US, "%.1f°C", s.temperatureC)
                : "--.-°C";
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        paint.setColor(s.hasTemperature ? 0xFFFFD180 : 0xFF78909C);
        float tempSize = 68f;
        paint.setTextSize(tempSize);
        while (tempSize > 24f && paint.measureText(tempText) > WIDTH - 28f) {
            tempSize -= 2f;
            paint.setTextSize(tempSize);
        }
        canvas.drawText(tempText, WIDTH / 2f, 118f, paint);

        // Влажность.
        String humText = s.hasHumidity
                ? "Влажность " + s.humidity + "%"
                : "Влажность --%";
        paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        paint.setColor(s.hasHumidity ? 0xFF81D4FA : 0xFF78909C);
        float humSize = 27f;
        paint.setTextSize(humSize);
        while (humSize > 16f && paint.measureText(humText) > WIDTH - 28f) {
            humSize -= 1f;
            paint.setTextSize(humSize);
        }
        canvas.drawText(humText, WIDTH / 2f, 160f, paint);

        // Разделитель.
        paint.setColor(0xFF263B4D);
        paint.setStrokeWidth(1f);
        canvas.drawLine(22f, 174f, WIDTH - 22f, 174f, paint);

        // Время последних данных.
        paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.NORMAL));
        paint.setTextSize(13f);
        paint.setColor(0xFF90A4AE);
        String updated = s.changedAtMs > 0
                ? "Изменено: " + SensorState.formatTime(s.changedAtMs)
                : (s.status != null && s.status.contains("Датчик выключен")
                    ? "Датчик выключен" : "Ожидание данных…");
        canvas.drawText(fitText(updated, paint, WIDTH - 28f), WIDTH / 2f, 197f, paint);

        // Статус BLE.
        String status = s.status == null ? "—" : s.status;
        paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        paint.setTextSize(14f);
        int statusColor;
        if (status.contains("на связи")) {
            statusColor = 0xFFAED581;
        } else if (status.contains("Ошибка") || status.contains("Таймаут")
                || status.contains("отклонен") || status.contains("заполните")
                || status.contains("неверный")) {
            statusColor = 0xFFEF9A9A;
        } else {
            statusColor = 0xFFB0BEC5;
        }
        paint.setColor(statusColor);
        canvas.drawText(fitText(status, paint, WIDTH - 28f), WIDTH / 2f, 222f, paint);

        ByteArrayOutputStream jpeg = new ByteArrayOutputStream(16 * 1024);
        bitmap.compress(Bitmap.CompressFormat.JPEG, 88, jpeg);
        return jpeg.toByteArray();
    }

    private static String fitText(String text, Paint paint, float maxWidth) {
        if (paint.measureText(text) <= maxWidth) {
            return text;
        }
        String ellipsis = "…";
        int len = text.length();
        while (len > 1 && paint.measureText(text.substring(0, len) + ellipsis) > maxWidth) {
            len--;
        }
        return text.substring(0, Math.max(1, len)) + ellipsis;
    }
}
