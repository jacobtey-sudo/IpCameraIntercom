package uk.co.speedfox.intercomtest;

import java.io.IOException;

/** Ошибка ISAPI с HTTP-кодом ответа (если он был). */
public class IsapiException extends IOException {

    private final int code;

    public IsapiException(String message) {
        super(message);
        this.code = -1;
    }

    public IsapiException(int code, String message) {
        super(message);
        this.code = code;
    }

    public IsapiException(int code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public int getCode() {
        return code;
    }
}
