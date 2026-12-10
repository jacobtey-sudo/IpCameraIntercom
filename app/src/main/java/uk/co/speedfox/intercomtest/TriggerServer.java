package uk.co.speedfox.intercomtest;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Простой HTTP-сервер на планшете — «вызов» с панели, у которой нет
 * штатного события звонка, или из Home Assistant/скрипта.
 *
 *   GET /ring            — имитировать звонок
 *   GET /open            — открыть замок
 *   GET /status          — состояние и настройки
 *   ?token=...           — если в настройках задан токен
 */
public final class TriggerServer {

    private static final String TAG = "TriggerServer";

    public interface Handler {
        void onRing(String source);

        void onUnlockRequested();

        String status();
    }

    private final Handler handler;
    private final ThreadFactory threadFactory;
    private ExecutorService workers;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;
    private String token = "";

    public TriggerServer(Handler handler) {
        this.handler = handler;
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "intercom-trigger");
            thread.setDaemon(true);
            return thread;
        };
        threadFactory = factory;
        workers = Executors.newCachedThreadPool(factory);
    }

    public synchronized void start(int port, String token) {
        stop();
        if (workers.isShutdown()) {
            workers = Executors.newCachedThreadPool(threadFactory);
        }
        this.token = token == null ? "" : token.trim();
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(port));
            serverSocket.setSoTimeout(1000);
            running = true;
            acceptThread = new Thread(this::acceptLoop, "intercom-trigger-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "HTTP-триггер слушает порт " + port);
        } catch (IOException e) {
            Log.e(TAG, "Не удалось запустить HTTP-сервер на порту " + port, e);
            CallBus.status("HTTP-триггер: порт " + port + " занят (" + e.getMessage() + ")");
            closeServer();
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                socket.setSoTimeout(5000);
                workers.execute(() -> handle(socket));
            } catch (SocketTimeoutException ignored) {
                // проверяем running и продолжаем
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "accept: " + e.getMessage());
                }
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket client = socket) {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
            String requestLine = reader.readLine();
            if (requestLine == null) {
                return;
            }
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                            line.substring(colon + 1).trim());
                }
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                respond(client, 400, "Bad request");
                return;
            }
            String target = parts[1];
            String path = target;
            Map<String, String> query = new HashMap<>();
            int question = target.indexOf('?');
            if (question >= 0) {
                path = target.substring(0, question);
                parseQuery(target.substring(question + 1), query);
            }

            if (!token.isEmpty() && !token.equals(headers.get("x-token")) && !token.equals(query.get("token"))) {
                respond(client, 403, "Forbidden");
                return;
            }

            switch (path) {
                case "/ring":
                case "/call":
                    handler.onRing("http");
                    respond(client, 200, "OK ring");
                    break;
                case "/open":
                case "/unlock":
                    handler.onUnlockRequested();
                    respond(client, 200, "OK open");
                    break;
                case "/status":
                    respond(client, 200, handler.status());
                    break;
                case "/":
                    respond(client, 200,
                            "IpCameraIntercom trigger\n"
                                    + "GET /ring   - simulate doorbell\n"
                                    + "GET /open   - unlock\n"
                                    + "GET /status - status\n"
                                    + (token.isEmpty() ? "" : "token required: ?token=...\n"));
                    break;
                default:
                    respond(client, 404, "Not found");
            }
        } catch (IOException e) {
            Log.d(TAG, "Запрос оборвался: " + e.getMessage());
        } catch (RuntimeException e) {
            Log.w(TAG, "Ошибка обработки запроса", e);
        }
    }

    private static void parseQuery(String query, Map<String, String> out) {
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(pair.substring(0, eq), pair.substring(eq + 1));
            } else if (!pair.isEmpty()) {
                out.put(pair, "");
            }
        }
    }

    private static void respond(Socket socket, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = code == 200 ? "OK" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : "Bad Request";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    public synchronized void stop() {
        running = false;
        closeServer();
        Thread thread = acceptThread;
        acceptThread = null;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        workers.shutdownNow();
        try {
            workers.awaitTermination(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeServer() {
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // ничего
            }
            serverSocket = null;
        }
    }
}
