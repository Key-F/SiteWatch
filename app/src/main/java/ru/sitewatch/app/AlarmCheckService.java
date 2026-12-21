package ru.sitewatch.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.concurrent.Future;

/** Owns one visible, user-scheduled batch. Never started directly at boot. */
public final class AlarmCheckService extends Service {
    private static final String CHANNEL = "scheduled_progress";
    private static final int NOTICE = 53;
    private static final long MAX_RUN = 9 * 60_000L;
    // Accessed only from main-thread service/receiver callbacks.
    private static AlarmCheckService running;
    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock cpu;
    private Future<?> task;
    private Runnable observer;
    private long planned;
    private int id;

    static boolean request(Context c, int id, long planned) {
        try {
            Intent intent = new Intent(c, AlarmCheckService.class)
                    .putExtra("job", id).putExtra("due", planned);
            return c.startForegroundService(intent) != null;
        } catch (IllegalStateException | SecurityException denied) {
            CheckTrace.event(c, "Android отклонил запуск службы. Используем планировщик");
            return false;
        }
    }

    static boolean runningFor(long due) {
        return running != null && running.planned == due;
    }

    // If the persisted job catches up during a long check, let it watch
    // this run, retaining the system retry if the process is killed.
    static boolean observe(long due, Runnable onFinished) {
        if (!runningFor(due)) return false;
        running.observer = onFinished;
        return true;
    }

    private void foreground() {
        NotificationChannel progress = new NotificationChannel(CHANNEL,
                "Проверка по расписанию", NotificationManager.IMPORTANCE_LOW);
        progress.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(progress);
        Intent open = new Intent(this, MainActivity.class).setAction(ResultNotifications.HISTORY)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Notification.Builder n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_pulse)
                .setContentTitle("Проверка по расписанию")
                .setContentText("Проверяем сайты через мобильную сеть")
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, NOTICE, open,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        if (Build.VERSION.SDK_INT >= 31) n.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTICE, n.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTICE, n.build());
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (task != null) return START_NOT_STICKY;
        planned = intent == null ? 0 : intent.getLongExtra("due", 0);
        id = intent == null ? 0 : intent.getIntExtra("job", 0);
        try {
            foreground();
            if (!Scheduler.matches(this, id, planned) || planned > System.currentTimeMillis() || CheckJob.running()) {
                stopSelf();
                return START_NOT_STICKY;
            }
            cpu = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "SiteWatch:scheduled");
            cpu.setReferenceCounted(false);
            cpu.acquire(MAX_RUN + 10_000);
            running = this;
            CheckTrace.event(this, "Проверка запущена по сигналу");
            task = Runner.start(this, planned, success -> {
                if (running != this) return;
                try {
                    // Failure leaves the original persistent job intact.
                    if (success) Scheduler.finishAlarm(this, id, planned, observer != null);
                } finally {
                    task = null;
                    finishRun();
                }
            });
            main.postDelayed(() -> {
                CheckTrace.event(this, "Превышено время проверки. Продолжит планировщик");
                finishRun();
            }, MAX_RUN);
        } catch (RuntimeException denied) {
            CheckTrace.event(this, "Служба недоступна. Используем планировщик");
            finishRun();
            Scheduler.accelerate(this, id, planned);
        }
        return START_NOT_STICKY;
    }

    private void finishRun() {
        release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void release() {
        main.removeCallbacksAndMessages(null);
        if (running == this) running = null;
        if (task != null) task.cancel(true);
        task = null;
        if (cpu != null && cpu.isHeld()) cpu.release();
        cpu = null;
        Runnable listener = observer;
        observer = null;
        if (listener != null) listener.run();
    }

    @Override public void onTimeout(int startId, int fgsType) {
        CheckTrace.event(this, "Android завершил фоновую службу");
        finishRun();
    }

    @Override public void onDestroy() {
        release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
