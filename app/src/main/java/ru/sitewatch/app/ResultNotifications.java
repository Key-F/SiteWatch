package ru.sitewatch.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/** One replaceable result for the most recent batch, whether scheduled or manual. */
final class ResultNotifications {
    static final String HISTORY = "ru.sitewatch.app.SHOW_HISTORY";
    private static final String CHANNEL = "check_results";
    private static final int ID = 52;

    private ResultNotifications() { }

    static void prepare(Context c) {
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                "Результаты проверок", NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("Итог ручной или фоновой проверки всех сайтов");
        manager.createNotificationChannel(channel);
    }

    static boolean permissionMissing(Context c) {
        return Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED;
    }

    static boolean enabled(Context c) {
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        if (permissionMissing(c) || !manager.areNotificationsEnabled()) return false;
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return channel != null && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    static void post(Context c, CheckSummary summary, boolean scheduled) {
        try {
            prepare(c);
            if (!enabled(c)) return;
            Intent open = new Intent(c, MainActivity.class).setAction(HISTORY)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent tap = PendingIntent.getActivity(c, ID, open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            int icon = summary.allOk() ? R.drawable.status_ok : R.drawable.status_error;
            Notification redacted = new Notification.Builder(c, CHANNEL)
                    .setSmallIcon(icon).setContentTitle(summary.title())
                    .setContentText("Откройте журнал для просмотра результатов").build();
            Notification notice = new Notification.Builder(c, CHANNEL)
                    .setSmallIcon(icon)
                    .setColor(summary.allOk() ? 0xff006e64 : 0xffac3935)
                    .setContentTitle(summary.title())
                    .setSubText(scheduled ? "По расписанию · SIM" : "Вручную · SIM")
                    .setContentText(summary.body())
                    .setStyle(new Notification.BigTextStyle().bigText(summary.expanded()))
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(redacted)
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .build();
            c.getSystemService(NotificationManager.class).notify(ID, notice);
        } catch (SecurityException | IllegalArgumentException ignored) {
            // Permission or channel availability may change between the checks and notify().
        }
    }
}
