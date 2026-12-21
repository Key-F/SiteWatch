package ru.sitewatch.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import static ru.sitewatch.app.Screen.*;

/** Android reports its own restrictions, but not the manufacturer's sleep or startup rules. */
final class BatteryGuide {
    private final Activity activity;
    private final LinearLayout body;
    private final AlertDialog dialog;

    private BatteryGuide(Activity a) {
        activity = a;
        ScrollView scroll = new ScrollView(a);
        body = new LinearLayout(a);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(22), dp(4), dp(22), dp(12));
        scroll.addView(body, MATCH, WRAP);
        dialog = new AlertDialog.Builder(a).setTitle("Работа в фоне")
                .setView(scroll).setNegativeButton("Закрыть", null).create();
    }

    private static boolean brand(String name) {
        return name.equalsIgnoreCase(Build.MANUFACTURER) || name.equalsIgnoreCase(Build.BRAND);
    }

    static boolean samsung() {
        return brand("samsung");
    }

    private static Boolean restricted(Context c) {
        if (Build.VERSION.SDK_INT < 28) return null;
        ActivityManager manager = c.getSystemService(ActivityManager.class);
        return manager == null ? null : manager.isBackgroundRestricted();
    }

    static String hint(Context c) {
        String signal = Scheduler.exactAllowed(c) ? "Точный сигнал доступен." : "Точный сигнал не разрешён.";
        if (Boolean.TRUE.equals(restricted(c))) return signal + " Android ограничил работу в фоне.";
        return signal + " Нажмите, чтобы проверить настройки телефона.";
    }

    static void show(Activity a) {
        BatteryGuide guide = new BatteryGuide(a);
        guide.schedule();
        guide.background();
        guide.manufacturer();
        guide.optimization();
        guide.dialog.show();
    }

    private void schedule() {
        if (Build.VERSION.SDK_INT >= 31 && !Scheduler.exactAllowed(activity)) {
            heading("Точный сигнал не разрешён");
            paragraph("Для запуска по расписанию с выключенным экраном разрешите точные сигналы. "
                    + "Без них Android может отложить проверку. Звонка будильника не будет.");
            button("Будильники и напоминания",
                    new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri()),
                    new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM));
        } else {
            heading("Точный сигнал доступен");
            paragraph("Даже с точным сигналом телефон может задержать проверку или отправку отчёта.");
        }
    }

    private void background() {
        Boolean limited = restricted(activity);
        if (Boolean.TRUE.equals(limited)) {
            heading("Android ограничил работу в фоне");
            paragraph("Откройте «О приложении» → «Батарея» и разрешите работу в фоне.");
        } else {
            heading(limited == null ? "Настройки Android" : "Android не сообщает об ограничении");
            paragraph("Производитель телефона может отдельно ограничивать запуск при выключенном экране.");
        }
        button("О приложении", new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()));
    }

    private void manufacturer() {
        if (brand("huawei")) {
            heading("Если Huawei пропускает проверки");
            paragraph("В настройках найдите «Запуск приложений». Отключите автоматическое управление для «Пульса сайтов». "
                    + "Вручную включите «Автозапуск», «Косвенный запуск» и «Работа в фоновом режиме».");
            paragraph("В разделе «Батарея» → «Другие настройки батареи» включите "
                    + "«Подключение к сети, когда устройство в спящем режиме».");
        } else if (samsung()) {
            heading("Если Samsung задерживает проверки");
            paragraph("В разделе «Батарея» → «Ограничения в фоновом режиме» откройте "
                    + "«Не уходят в сон автоматически» или «Неспящие приложения». "
                    + "Нажмите «+» → «Пульс сайтов» → «Добавить».");
        } else return;
        button("Батарея", new Intent(Intent.ACTION_POWER_USAGE_SUMMARY));
    }

    private void optimization() {
        PowerManager power = activity.getSystemService(PowerManager.class);
        heading("Оптимизация батареи");
        if (power == null) paragraph("Проверьте настройки приложения в системном списке.");
        else if (power.isIgnoringBatteryOptimizations(activity.getPackageName())) {
            paragraph("«Пульс сайтов» уже в списке исключений Android.");
        } else {
            paragraph("Приложение не входит в список исключений. Если отчёты задерживаются, "
                    + "выберите «Все приложения» → «Пульс сайтов» и отключите оптимизацию только для него. "
                    + "Это может увеличить расход заряда.");
        }
        button("Оптимизация батареи", new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
    }

    private Uri packageUri() {
        return Uri.fromParts("package", activity.getPackageName(), null);
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private void heading(String text) {
        TextView title = new TextView(activity);
        title.setText(text);
        title.setTextSize(16);
        title.setTextColor(INK);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setPadding(0, dp(16), 0, 0);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        body.addView(title, MATCH, WRAP);
    }

    private void paragraph(String text) {
        TextView description = new TextView(activity);
        description.setText(text);
        description.setTextSize(14);
        description.setTextColor(MUTED);
        description.setPadding(0, dp(6), 0, dp(5));
        body.addView(description, MATCH, WRAP);
    }

    private void button(String text, Intent... targets) {
        Button button = new Button(activity);
        button.setText(text);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setTextColor(GREEN);
        button.setOnClickListener(v -> {
            for (Intent target : targets) {
                if (start(activity, target)) {
                    // onResume refreshes both the card and the next alarm.
                    dialog.dismiss();
                    return;
                }
            }
            Toast.makeText(activity, "Найдите «" + text + "» в настройках телефона", Toast.LENGTH_LONG).show();
            if (start(activity, new Intent(Settings.ACTION_SETTINGS))) dialog.dismiss();
        });
        body.addView(button, MATCH, WRAP);
    }

    private static boolean start(Activity a, Intent intent) {
        try {
            a.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException unavailable) {
            return false;
        }
    }
}
