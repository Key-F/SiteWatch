package ru.sitewatch.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

/** Public settings screens only. Android's background restriction and Samsung's sleep list are separate. */
final class BatteryGuide {
    private BatteryGuide() { }

    static boolean samsung() {
        return "samsung".equalsIgnoreCase(Build.MANUFACTURER) || "samsung".equalsIgnoreCase(Build.BRAND);
    }

    private static boolean restricted(Context c) {
        if (Build.VERSION.SDK_INT < 28) return false;
        ActivityManager manager = c.getSystemService(ActivityManager.class);
        return manager != null && manager.isBackgroundRestricted();
    }

    static String hint(Context c) {
        if (restricted(c)) return "Android ограничил работу в фоне. Проверьте настройки батареи.";
        if (Build.VERSION.SDK_INT < 28) return "Как проверить настройки батареи для «Пульса сайтов»";
        return "Фоновая работа разрешена. Настройки батареи и помощь при задержках.";
    }

    static void show(Activity a) {
        boolean galaxy = samsung();
        boolean limited = restricted(a);
        String status = limited ? "Android ограничил работу приложения в фоне. "
                : Build.VERSION.SDK_INT >= 28 ? "Фоновая работа разрешена. Если проверки приходят вовремя, менять ничего не нужно. "
                : "";
        String steps = "Кнопка «О приложении» откроет карточку «Пульса сайтов». В ней выберите «Батарея» "
                + "или «Расход заряда».";
        if (limited) steps += " Разрешите работу в фоне.";
        if (galaxy) steps += "\n\nЕсли проверки задерживаются, в настройках Samsung откройте «Батарея» → "
                + "«Ограничения в фоновом режиме» → «Не уходят в сон автоматически» или «Неспящие приложения». "
                + "Нажмите «+» → «Пульс сайтов» → «Добавить».";
        AlertDialog.Builder guide = new AlertDialog.Builder(a)
                .setTitle("Работа в фоне")
                .setMessage((status.isEmpty() ? "" : status.trim() + "\n\n") + steps)
                .setPositiveButton("О приложении", (dialog, id) -> open(a, false))
                .setNegativeButton("Закрыть", null);
        if (galaxy) guide.setNeutralButton("Батарея", (dialog, id) -> open(a, true));
        guide.show();
    }

    private static void open(Activity a, boolean battery) {
        Intent target = battery ? new Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
                : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", a.getPackageName(), null));
        if (start(a, target) || start(a, new Intent(Settings.ACTION_SETTINGS))) return;
        Toast.makeText(a, "Откройте настройки батареи на телефоне", Toast.LENGTH_LONG).show();
    }

    private static boolean start(Activity a, Intent intent) {
        try {
            a.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            return false;
        }
    }
}
