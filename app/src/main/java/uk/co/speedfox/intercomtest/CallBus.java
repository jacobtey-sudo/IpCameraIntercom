package uk.co.speedfox.intercomtest;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Внутрипроцессная шина событий домофона. Все колбэки доставляются в главный
 * поток, поэтому активности могут сразу обновлять интерфейс.
 */
public final class CallBus {

    public interface Listener {
        default void onRing(String source) {
        }

        default void onRingEnded() {
        }

        default void onUnlockResult(boolean success, String message) {
        }

        default void onStatus(String message) {
        }

        default void onAudioState(boolean active, String message) {
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private CallBus() {
    }

    public static void add(Listener listener) {
        if (listener != null && !LISTENERS.contains(listener)) {
            LISTENERS.add(listener);
        }
    }

    public static void remove(Listener listener) {
        LISTENERS.remove(listener);
    }

    public static void ring(String source) {
        dispatch(l -> l.onRing(source));
    }

    public static void ringEnded() {
        dispatch(Listener::onRingEnded);
    }

    public static void unlockResult(boolean success, String message) {
        dispatch(l -> l.onUnlockResult(success, message));
    }

    public static void status(String message) {
        dispatch(l -> l.onStatus(message));
    }

    public static void audioState(boolean active, String message) {
        dispatch(l -> l.onAudioState(active, message));
    }

    private static void dispatch(Consumer<Listener> action) {
        MAIN.post(() -> {
            for (Listener listener : LISTENERS) {
                try {
                    action.accept(listener);
                } catch (RuntimeException ignored) {
                    // один сломанный слушатель не должен ломать остальные
                }
            }
        });
    }
}
