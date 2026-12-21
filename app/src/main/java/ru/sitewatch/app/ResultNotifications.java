package ru.sitewatch.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.service.notification.StatusBarNotification;

/** One replaceable result for the most recent batch, whether scheduled or manual. */
final class ResultNotifications {
    static final String HISTORY = "ru.sitewatch.app.SHOW_HISTORY";
    private static final String CHANNEL = "check_results";
    private static final int ID = 52;
    private static final String WAITING = "waiting";
    private static final String DELIVERED = "Отчёты доставлены";
    private static final String QUEUED = "Отчёты в очереди";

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

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("result_notice", Context.MODE_PRIVATE);
    }

    private static String delivery(Sync.State s, String recordedFor) {
        if (!s.paired || s.disconnecting) return "";
        if (s.reauth) return "Нужно повторно подключить телефон";
        if (!s.session.equals(recordedFor)) return "";
        if (s.pending > 0) return QUEUED;
        if (!s.error.isEmpty()) return "Проверьте статус отправки";
        return s.lastSent > 0 ? DELIVERED : "";
    }

    // A retry can finish in another process lifetime. Only update a still-visible
    // notice from this pairing, without bringing back a dismissed notification.
    static void delivered(Context c, String session) {
        try {
            if (!session.equals(prefs(c).getString(WAITING, null))) return;
            prefs(c).edit().remove(WAITING).apply();
            if (!enabled(c)) return;
            NotificationManager manager = c.getSystemService(NotificationManager.class);
            for (StatusBarNotification item : manager.getActiveNotifications()) {
                if (item.getId() != ID) continue;
                Notification n = item.getNotification();
                String text = n.extras.getString(Notification.EXTRA_TEXT, "");
                String big = n.extras.getString(Notification.EXTRA_BIG_TEXT, "");
                if (!text.endsWith(QUEUED) || !big.endsWith(QUEUED)) return;
                Notification update = Notification.Builder.recoverBuilder(c, n)
                        .setOnlyAlertOnce(true)
                        .setContentText(text.replace(QUEUED, DELIVERED))
                        .setStyle(new Notification.BigTextStyle().bigText(big.replace(QUEUED, DELIVERED)))
                        .build();
                manager.notify(ID, update);
                return;
            }
        } catch (RuntimeException unavailable) {
            // A notification update is optional. The server already acknowledged the records.
        }
    }

    static void post(Context c, CheckSummary summary, boolean scheduled, String recordedFor) {
        try {
            prepare(c);
            if (!enabled(c)) return;
            Intent open = new Intent(c, MainActivity.class).setAction(HISTORY)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent tap = PendingIntent.getActivity(c, ID, open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            int icon = summary.allOk() ? R.drawable.status_ok : R.drawable.status_error;
            String delivery = "";
            try { delivery = delivery(Sync.state(c), recordedFor); }
            catch (RuntimeException unavailable) { /* Local results still apply. */ }
            Notification redacted = new Notification.Builder(c, CHANNEL)
                    .setSmallIcon(icon).setContentTitle(summary.title())
                    .setContentText("Откройте журнал для просмотра результатов").build();
            Notification notice = new Notification.Builder(c, CHANNEL)
                    .setSmallIcon(icon)
                    .setColor(summary.allOk() ? 0xff006e64 : 0xffac3935)
                    .setContentTitle(summary.title())
                    .setSubText(scheduled ? "По расписанию · SIM" : "Вручную · SIM")
                    .setContentText(summary.body() + (delivery.isEmpty() ? "" : " · " + delivery))
                    .setStyle(new Notification.BigTextStyle().bigText(summary.expanded()
                            + (delivery.isEmpty() ? "" : "\n" + delivery)))
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(redacted)
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .build();
            c.getSystemService(NotificationManager.class).notify(ID, notice);
            prefs(c).edit().putString(WAITING, QUEUED.equals(delivery) ? recordedFor : null).apply();
        } catch (SecurityException | IllegalArgumentException ignored) {
            // Permission or channel availability may change between the checks and notify().
        }
    }
}
