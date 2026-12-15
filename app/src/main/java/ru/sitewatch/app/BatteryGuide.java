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
        return samsung() ? "Как добавить «Пульс сайтов» в список неспящих приложений Samsung"
                : "Как разрешить проверки при выключенном экране";
    }

    static void show(Activity a) {
        boolean galaxy = samsung();
        boolean limited = restricted(a);
        String steps = galaxy
                ? "1. Откройте «Батарея» → «Ограничения в фоновом режиме». На некоторых моделях "
                    + "«Батарея» находится в разделе «Обслуживание устройства».\n\n"
                    + "2. Выберите «Не уходят в сон автоматически» или «Неспящие приложения».\n\n"
                    + "3. Нажмите «+», выберите «Пульс сайтов» и нажмите «Добавить»."
                : "В настройках приложения откройте «Батарея» или «Расход заряда» и разрешите работу в фоне. "
                    + "Если проверки задерживаются, выберите «Без ограничений».";
        AlertDialog.Builder guide = new AlertDialog.Builder(a)
                .setTitle(galaxy ? "Неспящие приложения" : "Работа в фоне")
                .setMessage((limited ? "Android ограничил работу приложения в фоне.\n\n" : "")
                        + steps + "\n\nРабота в фоне может увеличить расход заряда.")
                .setPositiveButton(galaxy ? "Батарея" : "Настройки приложения",
                        (dialog, id) -> open(a, galaxy))
                .setNegativeButton("Закрыть", null);
        if (galaxy && limited) {
            guide.setNeutralButton("О приложении", (dialog, id) -> open(a, false));
        }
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
