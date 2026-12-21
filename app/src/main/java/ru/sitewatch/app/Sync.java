package ru.sitewatch.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpRetryException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;

/** One opt-in server binding. Network operations never run in a database transaction. */
final class Sync {
    private static final String API = "https://felgon.ru/monitor/api/";
    private static final long REPORT_WAIT_MS = 45_000;
    private static final int OFF = 0, ACTIVE = 1, REAUTH = 2, LEAVING = 3;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    static Runnable listener;

    private Sync() {}

    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE monitor (id INTEGER PRIMARY KEY CHECK(id=1), mode INTEGER DEFAULT 0,"
                + " session TEXT DEFAULT '', token TEXT DEFAULT '', operator TEXT DEFAULT '',"
                + " location TEXT DEFAULT '', label TEXT DEFAULT '', error TEXT DEFAULT '', lastSent INTEGER DEFAULT 0,"
                + " config TEXT DEFAULT '', revision INTEGER DEFAULT 0, pending INTEGER DEFAULT 0)");
        db.execSQL("INSERT INTO monitor(id) VALUES(1)");
        // Independent of the limits and cleanup of the user's local history.
        db.execSQL("CREATE TABLE uploads (uuid TEXT PRIMARY KEY, payload TEXT NOT NULL, jpeg BLOB,"
                + " rejected INTEGER NOT NULL DEFAULT 0)");
    }

    static final class State {
        final boolean paired, reauth, disconnecting;
        final String operator, location, label, error, session;
        final int pending;
        final long lastSent;

        State(Cursor c) {
            paired = c.getInt(0) != OFF;
            reauth = c.getInt(0) == REAUTH;
            disconnecting = c.getInt(0) == LEAVING;
            operator = c.getString(1);
            location = c.getString(2);
            label = c.getString(3);
            lastSent = c.getLong(4);
            session = c.getString(8);
            pending = c.getInt(5);
            error = !c.getString(6).isEmpty() ? c.getString(6)
                    : c.getInt(7) != 0 ? "Сервер отклонил данные. Проверьте настройки и повторите отправку." : "";
        }
    }

    static State state(Context c) {
        try (Cursor row = Store.get(c).getReadableDatabase().rawQuery(
                "SELECT mode, operator, location, label, lastSent, (SELECT count(*) FROM uploads),"
                        + " error, pending<0 OR EXISTS(SELECT 1 FROM uploads WHERE rejected=1), session FROM monitor", null)) {
            row.moveToFirst();
            return new State(row);
        }
    }

    static String session(SQLiteDatabase db) {
        try (Cursor row = db.rawQuery("SELECT session FROM monitor WHERE mode=" + ACTIVE, null)) {
            return row.moveToFirst() ? row.getString(0) : null;
        }
    }

    /** Called inside Store.record. Never move an old or in-flight check to a new pairing. */
    static void enqueue(SQLiteDatabase db, String session, String site, long planned, long started, String zone,
                        Probe.Result r, byte[] jpeg, String note, int route) {
        if (!session.equals(session(db)) || route == Store.UNKNOWN) return;
        String id = UUID.randomUUID().toString();
        try {
            JSONObject data = new JSONObject().put("id", id).put("site", site).put("planned", planned)
                    .put("started", started).put("zone", zone).put("ok", r.ok).put("code", r.code)
                    .put("duration", r.durationMs).put("detail", r.detail).put("note", note)
                    .put("route", route == Store.MOBILE ? "mobile" : "skipped");
            ContentValues values = new ContentValues();
            values.put("uuid", id);
            values.put("payload", data.toString());
            values.put("jpeg", jpeg);
            db.insertOrThrow("uploads", null, values);
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void changed() {
        new Handler(Looper.getMainLooper()).post(() -> { if (listener != null) listener.run(); });
    }

    private static void done(Consumer<String> callback, String message) {
        new Handler(Looper.getMainLooper()).post(() -> callback.accept(message));
        changed();
    }

    static void pair(Context context, String code, Consumer<String> callback) {
        Context c = context.getApplicationContext();
        worker.execute(() -> {
            try {
                State before = state(c);
                if (before.paired && !before.reauth) {
                    done(callback, "Сначала отключите прежнюю привязку.");
                    return;
                }
                JSONObject reply = post(c, null, "pair", null, new JSONObject().put("code", code.trim()));
                String token = reply.getString("token");
                if (!token.matches("[!-~]{1,2048}") || token.equals("null")) throw new IOException();
                SQLiteDatabase db = Store.get(c).getWritableDatabase();
                db.beginTransaction();
                try {
                    db.delete("uploads", null, null);
                    db.execSQL("UPDATE monitor SET mode=?,session=?,token=?,operator=?,location=?,label=?,"
                            + "error='',lastSent=0,config='',pending=0", new Object[]{ACTIVE, UUID.randomUUID().toString(),
                            token, reply.getString("operator"), reply.getString("location"), reply.getString("label")});
                    writeConfig(c, db, true);
                    db.setTransactionSuccessful();
                } finally { db.endTransaction(); }
                schedule(c);
                done(callback, "");
            } catch (HttpError failure) {
                done(callback, failure.permanent() ? "Код не принят. Проверьте ввод или получите новый код."
                        : "Сервер временно недоступен. Повторите позже.");
            } catch (IOException | JSONException | RuntimeException failure) {
                done(callback, "Не удалось подключиться к серверу. Проверьте интернет и повторите попытку.");
            }
        });
    }

    // Stop collection immediately, even offline. Only the authenticated unpair request remains.
    static void unpair(Context context, Consumer<String> callback) {
        Context c = context.getApplicationContext();
        try {
            SQLiteDatabase db = Store.get(c).getWritableDatabase();
            db.beginTransaction();
            try {
                db.delete("uploads", null, null);
                if (state(c).reauth) forget(db);
                else db.execSQL("UPDATE monitor SET mode=?,config='',pending=1,error='' WHERE mode=?",
                        new Object[]{LEAVING, ACTIVE});
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
            schedule(c);
            done(callback, "");
        } catch (RuntimeException failure) {
            done(callback, "Не удалось отключить синхронизацию. Повторите попытку.");
        }
    }

    private static void forget(SQLiteDatabase db) {
        db.execSQL("UPDATE monitor SET mode=0,session='',token='',operator='',location='',label='',"
                + "error='',lastSent=0,config='',pending=0");
    }

    private static void writeConfig(Context c, SQLiteDatabase db, boolean force) throws JSONException {
        if (session(db) == null) return;
        Plan plan = Scheduler.read(c);
        JSONArray days = new JSONArray();
        for (int day = 0; day < 7; day++) {
            JSONArray times = new JSONArray();
            if (plan.selected(day)) for (int minute : plan.times(day)) times.put(minute);
            days.put(times);
        }
        JSONArray sites = new JSONArray();
        for (Store.Site site : Store.get(c).sites()) sites.put(site.url);
        String payload = new JSONObject().put("enabled", plan.enabled).put("zone", ZoneId.systemDefault().getId())
                .put("days", days).put("sites", sites).put("shots", plan.shots).toString();
        // Keep only the latest local plan. Replays always use the same revision.
        db.execSQL("UPDATE monitor SET config=?,revision=max(revision+1,?),pending=1 WHERE config<>? OR ?=1",
                new Object[]{payload, System.currentTimeMillis(), payload, force ? 1 : 0});
    }

    static void config(Context context) {
        config(context.getApplicationContext(), false);
    }

    static void retry(Context context) {
        config(context.getApplicationContext(), true);
    }

    private static void config(Context c, boolean force) {
        try {
            SQLiteDatabase db = Store.get(c).getWritableDatabase();
            db.beginTransaction();
            try {
                writeConfig(c, db, force);
                if (force) {
                    db.execSQL("UPDATE uploads SET rejected=0");
                    db.execSQL("UPDATE monitor SET pending=1 WHERE mode=" + LEAVING);
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
            schedule(c);
        } catch (RuntimeException | JSONException ignored) {
            // The local check schedule remains independent of reporting.
        }
    }

    static boolean pending(Context c) {
        try (Cursor row = Store.get(c).getReadableDatabase().rawQuery(
                "SELECT 1 FROM monitor WHERE mode IN (" + ACTIVE + "," + LEAVING + ")"
                        + " AND (pending=1 OR EXISTS(SELECT 1 FROM uploads WHERE rejected=0))", null)) {
            return row.moveToFirst();
        }
    }

    static void reserve(Context c) {
        try { UploadJob.schedule(c); }
        catch (RuntimeException ignored) { } // Immediate delivery still has a chance.
    }

    static void schedule(Context context) {
        Context c = context.getApplicationContext();
        try { if (!pending(c)) return; }
        catch (RuntimeException unavailable) { return; }
        reserve(c);
        send(c, null, null);
    }

    // Called only on Runner's worker thread, after the temporary cellular binding ends.
    static void finishBatch(Context c, Network assigned) {
        try {
            State before = state(c);
            if (!before.paired || before.disconnecting) return;
            if (before.pending > 0 && !before.reauth && pending(c))
                CheckTrace.event(c, "Отправляем отчёты · " + before.pending);
            ReportDelivery.await(() -> submit(c, assigned, null, false), () -> pending(c),
                    () -> UploadJob.retrySoon(c), REPORT_WAIT_MS);
            if (before.pending > 0 || before.reauth) traceDelivery(c);
        } catch (RuntimeException unavailable) {
            // Upload failures do not undo a successful local measurement.
            reserve(c);
            CheckTrace.event(c, "Сбой отправки отчётов");
        }
    }

    private static void traceDelivery(Context c) {
        State s = state(c);
        if (!s.paired || s.disconnecting) return;
        if (s.reauth) CheckTrace.event(c, "Отправка остановлена. Нужна повторная привязка");
        else if (pending(c)) CheckTrace.event(c, s.pending == 0 ? "Настройки в очереди на отправку"
                : "Отправка в очереди · отчётов " + s.pending);
        else if (s.pending > 0 || !s.error.isEmpty()) CheckTrace.event(c, "Сбой отправки отчётов");
        else if (s.lastSent != 0) {
            CheckTrace.event(c, "Отчёты доставлены");
            new Handler(Looper.getMainLooper()).post(() -> ResultNotifications.delivered(c, s.session));
        }
    }

    private static final class Request {
        final String session, token, action;
        final long revision;
        final JSONObject body;

        Request(Cursor row, String action, JSONObject body) {
            session = row.getString(0);
            token = row.getString(1);
            revision = row.getLong(2);
            this.action = action;
            this.body = body;
        }
    }

    private static Request next(SQLiteDatabase db) throws JSONException {
        try (Cursor account = db.rawQuery("SELECT session,token,revision,mode,pending,config FROM monitor", null)) {
            account.moveToFirst();
            int mode = account.getInt(3);
            if (mode == LEAVING && account.getInt(4) == 1) return new Request(account, "unpair", new JSONObject());
            if (mode != ACTIVE) return null;
            if (account.getInt(4) == 1) {
                JSONObject payload = new JSONObject(account.getString(5)).put("revision", account.getLong(2));
                return new Request(account, "config", payload);
            }
            try (Cursor result = db.rawQuery("SELECT payload,jpeg FROM uploads WHERE rejected=0 ORDER BY rowid LIMIT 1", null)) {
                if (!result.moveToFirst()) return null;
                JSONObject body = new JSONObject(result.getString(0));
                body.put("jpeg", result.isNull(1) ? "" : Base64.encodeToString(result.getBlob(1), Base64.NO_WRAP));
                return new Request(account, "result", body);
            }
        }
    }

    private static void acknowledge(SQLiteDatabase db, Request request, int code) {
        boolean unpair = request.action.equals("unpair");
        boolean auth = code == 401 || code == 403;
        boolean ok = code == 200;
        db.beginTransaction();
        try {
            // A disconnection or a newer configuration may have superseded this request.
            try (Cursor row = db.rawQuery("SELECT mode FROM monitor WHERE session=?", new String[]{request.session})) {
                if (!row.moveToFirst() || row.getInt(0) != (unpair ? LEAVING : ACTIVE)) return;
            }
            if (unpair && (ok || auth)) {
                forget(db);
            } else if (auth) {
                db.execSQL("UPDATE monitor SET mode=?,token='',error='Нужна повторная привязка.'", new Object[]{REAUTH});
            } else {
                if (request.action.equals("result")) {
                    db.execSQL(ok ? "DELETE FROM uploads WHERE uuid=?" : "UPDATE uploads SET rejected=1 WHERE uuid=?",
                            new Object[]{request.body.optString("id")});
                } else {
                    db.execSQL("UPDATE monitor SET pending=? WHERE revision=?", new Object[]{ok ? 0 : -1, request.revision});
                }
                if (ok) db.execSQL("UPDATE monitor SET error='',lastSent=?", new Object[]{System.currentTimeMillis()});
                else db.execSQL("UPDATE monitor SET error=?", new Object[]{"Сервер отклонил запрос (HTTP " + code + ")."});
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    static Future<?> send(Context context, Network assigned, Runnable complete) {
        return submit(context, assigned, complete, true);
    }

    private static Future<?> submit(Context context, Network assigned, Runnable complete, boolean traceReports) {
        Context c = context.getApplicationContext();
        return worker.submit(() -> {
            boolean attemptedReport = false;
            try {
                SQLiteDatabase db = Store.get(c).getWritableDatabase();
                long deadline = SystemClock.elapsedRealtime() + 90_000;
                while (!Thread.currentThread().isInterrupted() && SystemClock.elapsedRealtime() < deadline) {
                    Request request = next(db);
                    if (request == null) break;
                    if (Runner.measuring && !request.action.equals("unpair")) break;
                    if (!request.action.equals("unpair") && !request.session.equals(session(db))) continue;
                    int code = 200;
                    try {
                        if (request.action.equals("result")) attemptedReport = true;
                        JSONObject reply = post(c, assigned, request.action, request.token, request.body);
                        if (!reply.optBoolean("ok")) throw new IOException();
                    } catch (HttpError failure) {
                        if (!failure.permanent()) throw failure;
                        code = failure.code;
                    }
                    acknowledge(db, request, code);
                }
            } catch (IOException | JSONException | RuntimeException retry) {
                try {
                    Store.get(c).getWritableDatabase().execSQL(
                            "UPDATE monitor SET error='Нет связи с сервером. Отправка повторится автоматически.'"
                                    + " WHERE mode IN (" + ACTIVE + "," + LEAVING + ")");
                } catch (RuntimeException ignored) { }
            } finally {
                try {
                    // Report late delivery from a retry job or app resume too.
                    // The blocking path records its own outcome, including a timeout.
                    if (traceReports && attemptedReport) traceDelivery(c);
                } finally {
                    changed();
                    if (complete != null) new Handler(Looper.getMainLooper()).post(complete);
                }
            }
        });
    }

    private static final class HttpError extends IOException {
        final int code;
        HttpError(int code) { this.code = code; }
        boolean permanent() {
            return code >= 400 && code < 500 && code != 408 && code != 425 && code != 429;
        }
    }

    private static JSONObject post(Context c, Network assigned, String action, String token, JSONObject payload)
            throws IOException, JSONException {
        ConnectivityManager manager = c.getSystemService(ConnectivityManager.class);
        // Never send a report on a measurement-only SIM or a stale pre-VPN route.
        Network active = ReportDelivery.network(manager.getActiveNetwork(), assigned,
                manager.getBoundNetworkForProcess() != null);
        HttpsURLConnection http = (HttpsURLConnection) active.openConnection(new URL(API + action));
        try {
            http.setInstanceFollowRedirects(false);
            http.setUseCaches(false);
            http.setConnectTimeout(8_000);
            http.setReadTimeout(15_000);
            http.setRequestMethod("POST");
            http.setDoOutput(true);
            http.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (token != null) http.setRequestProperty("Authorization", "Bearer " + token);
            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            http.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = http.getOutputStream()) { out.write(body); }
            int code = http.getResponseCode();
            if (code != 200) throw new HttpError(code);
            try (InputStream input = http.getInputStream()) {
                ByteArrayOutputStream result = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                for (int n; (n = input.read(buffer)) != -1; ) {
                    if (result.size() + n > 65_536) throw new IOException();
                    result.write(buffer, 0, n);
                }
                return new JSONObject(result.toString("UTF-8"));
            }
        } catch (HttpRetryException response) {
            // Streaming POSTs may expose an authentication challenge as an exception.
            throw new HttpError(response.responseCode());
        } finally { http.disconnect(); }
    }
}
