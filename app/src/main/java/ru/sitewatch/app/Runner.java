package ru.sitewatch.app;

import android.content.Context;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import java.time.ZoneId;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

final class Runner {
    private static final ExecutorService queue = Executors.newSingleThreadExecutor();
    private static final Handler ui = new Handler(Looper.getMainLooper());
    static Runnable listener;
    static int active;
    static volatile boolean measuring;
    static String error;
    private static void notifyUi() { if (listener != null) listener.run(); }

    static Future<?> start(Context context, long planned, Consumer<Boolean> complete) {
        return start(context, planned, null, complete);
    }

    static Future<?> start(Context context, long planned, Network reportNetwork, Consumer<Boolean> complete) {
        Context c = context.getApplicationContext();
        active++;
        error = null;
        notifyUi();
        CheckSummary summary = new CheckSummary();
        AtomicReference<String> recordedFor = new AtomicReference<>();
        FutureTask<Boolean> task = new FutureTask<Boolean>(() -> {
            measuring = true;
            CheckTrace.event(c, planned == 0 ? "Ручная проверка. Запрашиваем мобильную сеть"
                    : "Запрашиваем мобильную сеть");
            try (MobileNetwork mobile = new MobileNetwork(c)) {
                Store db = Store.get(c);
                String session = Sync.session(db.getReadableDatabase());
                db.includeSavedChecks(planned, summary);
                mobile.acquire();
                CheckTrace.event(c, mobile.available() ? "Мобильная сеть получена" : "Мобильная сеть недоступна");
                for (Store.Site site : db.sites()) {
                    if (Thread.currentThread().isInterrupted()) return false;
                    if (!db.needsCheck(site, planned)) continue;
                    long started = System.currentTimeMillis();
                    String zone = ZoneId.systemDefault().getId();
                    boolean requested = mobile.available();
                    Probe.Result response = requested ? Probe.check(site.url, mobile)
                            : Probe.unavailable(site.url, CheckSummary.NO_NETWORK);
                    if (requested && !response.ok && response.code == 0 && !mobile.available()) {
                        response = Probe.unavailable(site.url, CheckSummary.LOST);
                    }
                    if (Thread.currentThread().isInterrupted()) return false;
                    byte[] image = null;
                    String note;
                    if (!requested) note = "Без мобильной сети страница не открывалась";
                    else if (!Scheduler.read(c).shots) note = "Снимки отключены";
                    else if (!response.ok) note = "Нет успешного ответа";
                    else if (response.html.isEmpty()) note = "Нет HTML для снимка";
                    else {
                        PageShot.Result shot = mobile.render(c, response.finalUrl);
                        image = shot.jpeg;
                        note = shot.note;
                    }
                    if (Thread.currentThread().isInterrupted()) return false;
                    if (db.record(site, planned, started, zone, response, image, note,
                            requested ? Store.MOBILE : Store.SKIPPED, session)) {
                        // Keep a fallback even if Android kills the process during the next site.
                        if (session != null) {
                            recordedFor.set(session);
                            Sync.reserve(c);
                        }
                        summary.add(site.url, response.ok, response.code, response.detail);
                    }
                    ui.post(Runner::notifyUi);
                }
                CheckTrace.event(c, "Результатов в журнале за проверку · " + summary.count());
                return true;
            } catch (InterruptedException stopped) {
                CheckTrace.event(c, "Проверка прервана");
                Thread.currentThread().interrupt();
                return false;
            } catch (RuntimeException ex) {
                CheckTrace.event(c, "Ошибка при проверке или сохранении");
                ui.post(() -> error = "Не удалось завершить проверку. Проверьте свободное место и повторите.");
                return false;
            } finally {
                // The WebView process binding and the cellular request have both been released.
                measuring = false;
                // Stay inside the wakeful check until the upload attempt finishes.
                // The next check cannot bind its WebView while this worker waits.
                Sync.finishBatch(c, reportNetwork);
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
                    try {
                        if (!isCancelled() && (!result || summary.count() > 0)) {
                            if (!result) summary.incomplete();
                            ResultNotifications.post(c, summary, planned != 0, recordedFor.get());
                        }
                    } finally {
                        complete.accept(result);
                        notifyUi();
                    }
                });
            }
        };
        queue.execute(task);
        return task;
    }
}
