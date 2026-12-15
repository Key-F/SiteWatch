package ru.sitewatch.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.time.ZoneId;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

final class Runner {
    private static final ExecutorService queue = Executors.newSingleThreadExecutor();
    private static final Handler ui = new Handler(Looper.getMainLooper());
    static Runnable listener;
    static int active;
    static String error;
    private static void notifyUi() { if (listener != null) listener.run(); }

    static Future<?> start(Context context, long planned, Consumer<Boolean> complete) {
        Context c = context.getApplicationContext();
        active++;
        error = null;
        notifyUi();
        FutureTask<Boolean> task = new FutureTask<Boolean>(() -> {
            try {
                Store db = Store.get(c);
                for (Store.Site site : db.sites()) {
                    if (Thread.currentThread().isInterrupted()) return false;
                    if (!db.needsCheck(site, planned)) continue;
                    long started = System.currentTimeMillis();
                    String zone = ZoneId.systemDefault().getId();
                    Probe.Result response = Probe.check(site.url);
                    if (Thread.currentThread().isInterrupted()) return false;
                    byte[] image = null;
                    String note;
                    if (!Scheduler.read(c).shots) note = "Снимки отключены";
                    else if (!response.ok) note = "Нет успешного ответа";
                    else if (response.html.isEmpty()) note = "Нет HTML для снимка";
                    else {
                        PageShot.Result shot = PageShot.render(c, response.finalUrl);
                        image = shot.jpeg;
                        note = shot.note;
                    }
                    if (Thread.currentThread().isInterrupted()) return false;
                    db.record(site, planned, started, zone, response, image, note);
                    ui.post(Runner::notifyUi);
                }
                return true;
            } catch (RuntimeException ex) {
                ui.post(() -> error = "Не удалось завершить проверку. Проверьте свободное место и повторите.");
                return false;
            }
        }) {
            @Override protected void done() {
                ui.post(() -> {
                    active--;
                    boolean result = false;
                    try { result = get(); }
                    catch (java.util.concurrent.CancellationException ignored) { }
                    catch (java.util.concurrent.ExecutionException ex) { error = "Проверка прервана"; }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    complete.accept(result);
                    notifyUi();
                });
            }
        };
        queue.execute(task);
        return task;
    }
}
