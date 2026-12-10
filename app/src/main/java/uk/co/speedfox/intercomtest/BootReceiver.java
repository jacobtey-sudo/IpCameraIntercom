package uk.co.speedfox.intercomtest;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Автозапуск сервиса после включения планшета или обновления приложения. */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            return;
        }
        AppConfig config = new AppConfig(context);
        if (!config.startOnBoot()) {
            Log.i(TAG, "Автозапуск отключён в настройках");
            return;
        }
        Log.i(TAG, "Запуск домофона после загрузки");
        IntercomService.startOnBoot(context);
    }
}
