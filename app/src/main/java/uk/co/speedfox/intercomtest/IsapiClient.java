package uk.co.speedfox.intercomtest;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Authenticator;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.Route;

/**
 * Клиент ISAPI для панели Hikvision/HiWatch.
 *
 * HTTP-запросы идут через OkHttp с собственной Digest-авторизацией, а
 * двусторонний звук — через отдельные сырые TCP-сокеты: после открытия
 * /audioData стандартные HTTP-библиотеки больше не дают доступ к потоку.
 */
public final class IsapiClient {

    private static final String TAG = "IsapiClient";
    private static final MediaType XML = MediaType.parse("application/xml; charset=UTF-8");
    private static final MediaType OCTET_STREAM = MediaType.parse("application/octet-stream");
    private static final Pattern STATUS_CODE = Pattern.compile("<statusCode>\\s*(\\d+)\\s*</statusCode>");
    private static final Pattern XML_MODEL = Pattern.compile("<model>([^<]*)</model>");
    private static final Pattern XML_NAME = Pattern.compile("<deviceName>([^<]*)</deviceName>");
    private static final Pattern XML_FIRMWARE = Pattern.compile("<firmwareVersion>([^<]*)</firmwareVersion>");
    private static final Pattern XML_SERIAL = Pattern.compile("<serialNumber>([^<]*)</serialNumber>");

    private final String host;
    private final int port;
    private final String user;
    private final String password;
    private final String baseUrl;
    private final AtomicInteger nonceCount = new AtomicInteger();
    private final OkHttpClient http;
    private final OkHttpClient streamHttp;

    private volatile Call alertCall;

    public IsapiClient(String host, String user, String password) {
        this(host, 80, user, password);
    }

    public IsapiClient(String host, int port, String user, String password) {
        this.host = host;
        this.port = port;
        this.user = user;
        this.password = password;
        this.baseUrl = "http://" + host + ":" + port;

        Authenticator digest = new Authenticator() {
            @Override
            public Request authenticate(Route route, Response response) {
                if (response.request().header("Authorization") != null) {
                    return null; // уже пробовали — не зацикливаемся
                }
                String challenge = null;
                for (String header : response.headers("WWW-Authenticate")) {
                    if (header.regionMatches(true, 0, "Digest", 0, 6)) {
                        challenge = header;
                        break;
                    }
                }
                if (challenge == null) {
                    return null;
                }
                String uri = response.request().url().encodedPath();
                if (response.request().url().encodedQuery() != null) {
                    uri += "?" + response.request().url().encodedQuery();
                }
                String authorization = HttpDigest.authorization(
                        response.request().method(),
                        uri,
                        IsapiClient.this.user,
                        IsapiClient.this.password,
                        challenge,
                        nonceCount.incrementAndGet(),
                        HttpDigest.randomCnonce());
                return response.request().newBuilder()
                        .header("Authorization", authorization)
                        .build();
            }
        };

        http = new OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .authenticator(digest)
                .retryOnConnectionFailure(true)
                .build();

        streamHttp = http.newBuilder()
                .readTimeout(45, TimeUnit.SECONDS)
                .build();
    }

    // ==== Информация об устройстве ======================================

    public String deviceInfo() throws IOException {
        return get("/ISAPI/System/deviceInfo");
    }

    /** Короткая строка для проверки связи: модель, прошивка, серийник. */
    public String deviceSummary() throws IOException {
        String xml = deviceInfo();
        String model = xmlValue(XML_MODEL, xml);
        String fw = xmlValue(XML_FIRMWARE, xml);
        String serial = xmlValue(XML_SERIAL, xml);
        StringBuilder sb = new StringBuilder();
        sb.append(model == null ? "Hikvision" : model);
        if (fw != null) {
            sb.append(", прошивка ").append(fw);
        }
        if (serial != null) {
            sb.append(", S/N ").append(serial);
        }
        return sb.toString();
    }

    // ==== Снимок с камеры ===============================================

    /**
     * JPEG-снимок канала панели: 101 — основной поток, 102 — подпоток.
     * Нужен, чтобы показать лицо посетителя сразу, пока RTSP ещё подключается.
     */
    public byte[] snapshot(int channel) throws IOException {
        String path = "/ISAPI/Streaming/channels/" + channel + "/picture";
        Request request = new Request.Builder()
                .url(baseUrl + path)
                .header("Accept", "image/jpeg")
                .get()
                .build();
        try (Response response = http.newCall(request).execute()) {
            int code = response.code();
            ResponseBody body = response.body();
            if (code < 200 || code >= 300) {
                throw new IsapiException(code, "GET " + path + ": HTTP " + code);
            }
            if (body == null) {
                throw new IsapiException("GET " + path + ": пустой ответ");
            }
            return body.bytes();
        } catch (IOException e) {
            if (e instanceof IsapiException) {
                throw e;
            }
            throw new IsapiException(-1, "GET " + path + ": " + e.getMessage(), e);
        }
    }

    // ==== Двусторонний звук =============================================

    public static final class AudioChannel {
        public final String id;
        /** null — панель не сообщила кодек, нужен выбор пользователя/fallback. */
        public final AudioCodec codec;

        public AudioChannel(String id, AudioCodec codec) {
            this.id = id;
            this.codec = codec;
        }
    }

    /**
     * Возвращает аудиоканал панели. Если список недоступен (не все прошивки
     * отдают /TwoWayAudio/channels), используется канал из настроек или "1".
     */
    public AudioChannel resolveAudioChannel(String preferredId) throws IOException {
        String fallbackId = preferredId == null || preferredId.isEmpty() ? "1" : preferredId;
        try {
            String xml = get("/ISAPI/System/TwoWayAudio/channels");
            List<AudioChannel> channels = parseChannels(xml);
            if (channels.isEmpty()) {
                return new AudioChannel(fallbackId, null);
            }
            if (!fallbackId.isEmpty()) {
                for (AudioChannel channel : channels) {
                    if (channel.id.equals(fallbackId)) {
                        return channel;
                    }
                }
            }
            return channels.get(0);
        } catch (IsapiException e) {
            if (e.getCode() == 401 || e.getCode() == 403) {
                throw e;
            }
            Log.w(TAG, "Не удалось получить список аудиоканалов: " + e.getMessage());
            return new AudioChannel(fallbackId, null);
        }
    }

    private List<AudioChannel> parseChannels(String xml) {
        List<AudioChannel> result = new ArrayList<>();
        Matcher block = Pattern.compile("<TwoWayAudioChannel>([\\s\\S]*?)</TwoWayAudioChannel>").matcher(xml);
        while (block.find()) {
            String body = block.group(1);
            Matcher idMatcher = Pattern.compile("<id>\\s*([^<]+?)\\s*</id>").matcher(body);
            if (!idMatcher.find()) {
                continue;
            }
            String id = idMatcher.group(1);
            Matcher codecMatcher = Pattern.compile("<audioCompressionType>\\s*([^<]*?)\\s*</audioCompressionType>")
                    .matcher(body);
            AudioCodec codec = codecMatcher.find() ? AudioCodec.fromIsapi(codecMatcher.group(1)) : null;
            result.add(new AudioChannel(id, codec));
        }
        if (result.isEmpty()) {
            Matcher idMatcher = Pattern.compile("<id>\\s*([^<]+?)\\s*</id>").matcher(xml);
            if (idMatcher.find()) {
                result.add(new AudioChannel(idMatcher.group(1), null));
            }
        }
        return result;
    }

    public void openAudioChannel(String channelId) throws IOException {
        putEmptyWithPostFallback("/ISAPI/System/TwoWayAudio/channels/" + channelId + "/open");
    }

    public void closeAudioChannel(String channelId) {
        try {
            putEmptyWithPostFallback("/ISAPI/System/TwoWayAudio/channels/" + channelId + "/close");
        } catch (IOException e) {
            Log.w(TAG, "Не удалось закрыть аудиоканал: " + e.getMessage());
        }
    }

    /** Сокет для отправки звука на панель (PUT /audioData). */
    public AudioSocket openAudioSend(String channelId) throws IOException {
        return openRawSocket("PUT", "/ISAPI/System/TwoWayAudio/channels/" + channelId + "/audioData");
    }

    /** Сокет для приёма звука с панели (GET /audioData). */
    public AudioSocket openAudioReceive(String channelId) throws IOException {
        return openRawSocket("GET", "/ISAPI/System/TwoWayAudio/channels/" + channelId + "/audioData");
    }

    // ==== Замок =========================================================

    /**
     * Включает/выключает штатное шумоподавление двустороннего аудио панели.
     * Панель сама чистит вход микрофона — это заметно снижает уличный шум.
     */
    public void setTwoWayAudioNoiseReduce(boolean enabled, int channel) throws IOException {
        String path = "/ISAPI/System/TwoWayAudio/channels/" + channel;
        String xml = get(path);
        String value = enabled ? "true" : "false";
        if (xml.contains("<noisereduce>")) {
            xml = xml.replaceAll("<noisereduce>.*?</noisereduce>",
                    "<noisereduce>" + value + "</noisereduce>");
        } else {
            xml = xml.replace("</TwoWayAudioChannel>",
                    "<noisereduce>" + value + "</noisereduce></TwoWayAudioChannel>");
        }
        putXml(path, xml);
        Log.i(TAG, "Шумоподавление панели: " + value);
    }

    public void unlock(UnlockMode mode, int outputId, int pulseMs) throws IOException {
        if (mode == UnlockMode.NONE) {
            throw new IsapiException("Открытие замка отключено в настройках");
        }
        IsapiException firstError = null;
        if (mode == UnlockMode.IO_TRIGGER || mode == UnlockMode.BOTH) {
            try {
                pulseOutput(outputId, pulseMs);
                return;
            } catch (IsapiException e) {
                Log.w(TAG, "IO trigger не сработал: " + e.getMessage());
                firstError = e;
            }
        }
        if (mode == UnlockMode.REMOTE_DOOR || mode == UnlockMode.BOTH) {
            try {
                remoteDoor();
                return;
            } catch (IsapiException e) {
                if (firstError != null) {
                    e.addSuppressed(firstError);
                }
                throw e;
            }
        }
        if (firstError != null) {
            throw firstError;
        }
        throw new IsapiException("Не удалось открыть замок");
    }

    private void pulseOutput(int outputId, int pulseMs) throws IOException {
        String path = "/ISAPI/System/IO/outputs/" + outputId + "/trigger";
        String high = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<IOPortData version=\"2.0\" xmlns=\"http://www.hikvision.com/ver20/XMLSchema\">"
                + "<outputState>high</outputState></IOPortData>";
        String low = high.replace("high", "low");

        putXml(path, high);
        try {
            Thread.sleep(Math.max(100, pulseMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            putXml(path, low);
        } catch (IOException e) {
            Log.w(TAG, "Не удалось вернуть реле в low: " + e.getMessage());
        }
    }

    private void remoteDoor() throws IOException {
        String path = "/ISAPI/AccessControl/RemoteControl/door/1";
        String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<RemoteControlDoor version=\"2.0\" xmlns=\"http://www.hikvision.com/ver20/XMLSchema\">"
                + "<cmd>open</cmd></RemoteControlDoor>";
        putXml(path, body);
    }

    // ==== Поток событий =================================================

    public interface AlertListener {
        void onAlert(String eventText);

        default void onConnected() {
        }
    }

    /**
     * Подключается к alertStream и читает его до обрыва. Метод блокирующий:
     * вызывать в отдельном потоке и переподключаться при IOException.
     */
    public void watchAlertStream(AlertListener listener) throws IOException {
        Request request = new Request.Builder()
                .url(baseUrl + "/ISAPI/Event/notification/alertStream")
                .header("Accept", "application/xml")
                .build();
        Call call = streamHttp.newCall(request);
        alertCall = call;
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) {
                throw new IsapiException(response.code(), "alertStream: HTTP " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IsapiException("alertStream: пустой ответ");
            }
            listener.onConnected();
            Log.i(TAG, "alertStream подключён");
            InputStream in = new BufferedInputStream(body.byteStream());
            ByteArrayOutputStream line = new ByteArrayOutputStream(512);
            StringBuilder window = new StringBuilder(4096);
            int b;
            while ((b = in.read()) >= 0) {
                if (b == '\n') {
                    String text = new String(line.toByteArray(), StandardCharsets.UTF_8).trim();
                    line.reset();
                    if (!text.isEmpty()) {
                        window.append(text).append('\n');
                        if (window.length() > 8192) {
                            window.delete(0, window.length() - 8192);
                        }
                        String block = lastEventBlock(window.toString());
                        if (block != null) {
                            logEvent(block);
                        }
                        if (isCallEvent(window.toString())) {
                            window.setLength(0);
                            listener.onAlert(text);
                        }
                    }
                } else if (b != '\r') {
                    line.write(b);
                    if (line.size() > 64 * 1024) {
                        line.reset();
                    }
                }
            }
            Log.i(TAG, "alertStream завершился (EOF)");
        } finally {
            if (alertCall == call) {
                alertCall = null;
            }
        }
    }

    /**
     * Проверяет последнее завершённое событие alertStream. На DS-I114W кнопка
     * вызова подключена к тревожному входу, поэтому звонок приходит как
     * {@code <eventType>IO</eventType>} с {@code <eventState>active</eventState>}.
     */
    static boolean isCallEvent(String window) {
        String block = lastEventBlock(window);
        if (block != null) {
            String lower = block.toLowerCase(Locale.US);
            if (lower.contains("<eventstate>inactive</eventstate>")) {
                return false;
            }
            String type = tagText(lower, "eventtype");
            if (type == null) {
                return false;
            }
            if ("io".equals(type)) {
                // Вход 1 — кнопка вызова; если номер не указан, считаем звонком.
                String input = tagText(lower, "inputioportid");
                return input == null || "1".equals(input);
            }
            return type.contains("call") || type.contains("doorbell") || type.contains("visitor")
                    || type.contains("videophone") || type.contains("alarm");
        }
        // Некоторые прошивки отдают события не XML-строками, а текстом.
        String lower = window.toLowerCase(Locale.US);
        return lower.contains("doorbell") || lower.contains("visitorcall") || lower.contains("videophonecall");
    }

    /** Последний целиком пришедший блок {@code <EventNotificationAlert>}. */
    private static String lastEventBlock(String window) {
        String lower = window.toLowerCase(Locale.US);
        int end = lower.lastIndexOf("</eventnotificationalert>");
        if (end < 0) {
            return null;
        }
        int start = lower.lastIndexOf("<eventnotificationalert", end);
        if (start < 0) {
            start = 0;
        }
        return window.substring(start, end);
    }

    /** Текст первого тега в уже приведённой к нижнему регистру строке. */
    private static String tagText(String lowerXml, String tag) {
        String open = "<" + tag + ">";
        int start = lowerXml.indexOf(open);
        if (start < 0) {
            return null;
        }
        start += open.length();
        int end = lowerXml.indexOf("</" + tag + ">", start);
        if (end < 0) {
            return null;
        }
        return lowerXml.substring(start, end).trim();
    }

    private long lastEventLogAt;
    private int alertEventCount;

    /** Пишет в лог типы приходящих событий: помогает понять, что реально шлёт панель. */
    private void logEvent(String block) {
        String lower = block.toLowerCase(Locale.US);
        String type = tagText(lower, "eventtype");
        String state = tagText(lower, "eventstate");
        String input = tagText(lower, "inputioportid");
        alertEventCount++;
        long now = System.currentTimeMillis();
        boolean interesting = type != null && !"videoloss".equals(type);
        if (interesting || now - lastEventLogAt > 15_000) {
            Log.i(TAG, "alertStream: type=" + type + " state=" + state
                    + " input=" + input + " всего=" + alertEventCount);
            lastEventLogAt = now;
        }
    }

    // ==== HTTP-помощники ================================================

    private String get(String path) throws IOException {
        Request request = new Request.Builder().url(baseUrl + path).get().build();
        return execute(request, "GET " + path);
    }

    private String putXml(String path, String xml) throws IOException {
        Request request = new Request.Builder()
                .url(baseUrl + path)
                .put(RequestBody.create(XML, xml))
                .build();
        return execute(request, "PUT " + path);
    }

    private String putEmptyWithPostFallback(String path) throws IOException {
        Request put = new Request.Builder()
                .url(baseUrl + path)
                .put(RequestBody.create(null, new byte[0]))
                .build();
        try {
            return execute(put, "PUT " + path);
        } catch (IsapiException e) {
            if (e.getCode() != 404 && e.getCode() != 405 && e.getCode() != 501) {
                throw e;
            }
            Request post = new Request.Builder()
                    .url(baseUrl + path)
                    .post(RequestBody.create(null, new byte[0]))
                    .build();
            return execute(post, "POST " + path);
        }
    }

    private String execute(Request request, String description) throws IOException {
        try (Response response = http.newCall(request).execute()) {
            int code = response.code();
            ResponseBody body = response.body();
            String text = body == null ? "" : body.string();
            if (code < 200 || code >= 300) {
                String hint = text.length() > 300 ? text.substring(0, 300) : text;
                throw new IsapiException(code, description + ": HTTP " + code
                        + (hint.isEmpty() ? "" : " — " + hint));
            }
            checkResponseStatus(code, text, description);
            return text;
        } catch (IOException e) {
            if (e instanceof IsapiException) {
                throw e;
            }
            throw new IsapiException(-1, description + ": " + e.getMessage(), e);
        }
    }

    private void checkResponseStatus(int httpCode, String xml, String description) throws IsapiException {
        if (xml == null || !xml.contains("<statusCode>")) {
            return;
        }
        Matcher matcher = STATUS_CODE.matcher(xml);
        if (matcher.find()) {
            int status = Integer.parseInt(matcher.group(1));
            if (status > 2) {
                throw new IsapiException(httpCode, description + ": ISAPI statusCode=" + status);
            }
        }
    }

    // ==== Сырые сокеты для звука ========================================

    public static final class AudioSocket implements Closeable {
        public final Socket socket;
        public final InputStream input;
        public final OutputStream output;

        AudioSocket(Socket socket, InputStream input, OutputStream output) {
            this.socket = socket;
            this.input = input;
            this.output = output;
        }

        @Override
        public void close() {
            closeQuietly(socket);
        }
    }

    private AudioSocket openRawSocket(String method, String path) throws IOException {
        String authorization = null;
        IOException lastError = null;

        for (int attempt = 0; attempt < 2; attempt++) {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(host, port), 6000);
                socket.setSoTimeout(10000);
                socket.setTcpNoDelay(true);

                OutputStream output = socket.getOutputStream();
                InputStream input = socket.getInputStream();
                writeRawRequest(output, method, path, authorization);

                RawHead head = readRawHead(input);
                if (head.code == 401 && authorization == null) {
                    String challenge = head.headers.get("www-authenticate");
                    if (challenge == null) {
                        throw new IsapiException(401, "audioData: 401 без WWW-Authenticate");
                    }
                    authorization = HttpDigest.authorization(method, path, user, password, challenge,
                            nonceCount.incrementAndGet(), HttpDigest.randomCnonce());
                    closeQuietly(socket);
                    continue;
                }
                if (head.code != 200) {
                    throw new IsapiException(head.code, "audioData: HTTP " + head.code + " " + head.reason);
                }

                socket.setSoTimeout(0);
                InputStream body = head.chunked ? new ChunkedInputStream(input) : input;
                return new AudioSocket(socket, body, output);
            } catch (IOException e) {
                closeQuietly(socket);
                if (e instanceof IsapiException) {
                    throw e;
                }
                lastError = e;
            }
        }
        throw lastError != null ? lastError : new IOException("audioData: не удалось подключиться");
    }

    private void writeRawRequest(OutputStream output, String method, String path, String authorization)
            throws IOException {
        StringBuilder sb = new StringBuilder(256);
        sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        sb.append("Host: ").append(host).append(':').append(port).append("\r\n");
        sb.append("User-Agent: IpCameraIntercom/2.0\r\n");
        sb.append("Accept: */*\r\n");
        if (authorization != null) {
            sb.append("Authorization: ").append(authorization).append("\r\n");
        }
        if ("PUT".equals(method)) {
            // Как и в оригинальном проекте: пустое тело, затем сырые аудиоданные.
            sb.append("Content-Type: application/octet-stream\r\n");
            sb.append("Content-Length: 0\r\n");
        }
        sb.append("Connection: keep-alive\r\n\r\n");
        output.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        output.flush();
    }

    private static final class RawHead {
        int code;
        String reason = "";
        boolean chunked;
        final Map<String, String> headers = new LinkedHashMap<>();
    }

    private static RawHead readRawHead(InputStream input) throws IOException {
        RawHead head = new RawHead();
        String statusLine = readLine(input);
        if (statusLine == null) {
            throw new EOFException("Соединение закрыто до ответа HTTP");
        }
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2) {
            throw new IOException("Некорректная строка статуса: " + statusLine);
        }
        try {
            head.code = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IOException("Некорректный HTTP-код: " + statusLine);
        }
        head.reason = parts.length > 2 ? parts[2] : "";

        String line;
        while ((line = readLine(input)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).trim().toLowerCase(Locale.US);
            String value = line.substring(colon + 1).trim();
            String prev = head.headers.get(key);
            head.headers.put(key, prev == null ? value : prev + ", " + value);
        }
        String transfer = head.headers.get("transfer-encoding");
        head.chunked = transfer != null && transfer.toLowerCase(Locale.US).contains("chunked");
        return head;
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        int b;
        while ((b = input.read()) >= 0) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buffer.write(b);
            }
        }
        if (b < 0 && buffer.size() == 0) {
            return null;
        }
        return new String(buffer.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    /** Декодер chunked-потока на случай, если прошивка отдаёт звук чанками. */
    private static final class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;
        private boolean eof;
        private boolean expectCrlf;

        ChunkedInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (eof) {
                return -1;
            }
            if (len == 0) {
                return 0;
            }
            if (remaining == 0) {
                if (expectCrlf) {
                    readCrlf();
                }
                long size = readChunkSize();
                if (size == 0) {
                    readTrailers();
                    eof = true;
                    return -1;
                }
                remaining = size;
                expectCrlf = true;
            }
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n < 0) {
                throw new EOFException("chunked-поток оборвался");
            }
            remaining -= n;
            return n;
        }

        @Override
        public int available() {
            return 0;
        }

        private long readChunkSize() throws IOException {
            String line = readLine(in);
            if (line == null) {
                throw new EOFException("chunked: нет размера чанка");
            }
            int semicolon = line.indexOf(';');
            if (semicolon >= 0) {
                line = line.substring(0, semicolon);
            }
            line = line.trim();
            if (line.isEmpty()) {
                throw new IOException("chunked: пустая строка размера чанка");
            }
            try {
                return Long.parseLong(line, 16);
            } catch (NumberFormatException e) {
                throw new IOException("chunked: некорректный размер " + line);
            }
        }

        private void readCrlf() throws IOException {
            int first = in.read();
            int second = first == '\r' ? in.read() : first;
            if (first < 0 || second != '\n') {
                throw new IOException("chunked: ожидался CRLF");
            }
        }

        private void readTrailers() throws IOException {
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                // заголовки trailers не нужны
            }
        }
    }

    // ==== Служебное =====================================================

    private static String xmlValue(Pattern pattern, String xml) {
        Matcher matcher = pattern.matcher(xml);
        if (!matcher.find()) {
            return null;
        }
        return matcher.group(1).trim()
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">");
    }

    public void close() {
        Call call = alertCall;
        if (call != null) {
            call.cancel();
            alertCall = null;
        }
        http.dispatcher().executorService().shutdown();
        streamHttp.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // ничего
            }
        }
    }
}
