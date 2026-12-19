package ru.sitewatch.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.ArrayList;
import java.util.List;

/** Local history and, for paired devices only, a separate delivery queue. */
final class Store extends SQLiteOpenHelper {
    private static Store singleton;
    static synchronized Store get(Context c) {
        if (singleton == null) singleton = new Store(c.getApplicationContext());
        return singleton;
    }

    private Store(Context context) {
        super(context, "watch.db", null, 3);
        setWriteAheadLoggingEnabled(true);
    }

    @Override public void onConfigure(SQLiteDatabase db) {
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE sites (id INTEGER PRIMARY KEY AUTOINCREMENT, url TEXT UNIQUE NOT NULL)");
        db.execSQL("INSERT INTO sites(url) VALUES ('https://consultant.ru/'),('https://login.consultant.ru/')");
        db.execSQL("CREATE TABLE checks (id INTEGER PRIMARY KEY AUTOINCREMENT, site INTEGER NOT NULL,"
                + " url TEXT NOT NULL, started INTEGER NOT NULL, planned INTEGER NOT NULL, zone TEXT NOT NULL,"
                + " code INTEGER NOT NULL, ok INTEGER NOT NULL, duration INTEGER NOT NULL, detail TEXT NOT NULL,"
                + " finalUrl TEXT NOT NULL, title TEXT NOT NULL, sha TEXT NOT NULL, bytes INTEGER NOT NULL,"
                + " partial INTEGER NOT NULL, preview TEXT NOT NULL, route INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX recent ON checks(site, id)");
        createRunIndex(db);
        db.execSQL("CREATE TABLE shots (entry INTEGER PRIMARY KEY REFERENCES checks(id) ON DELETE CASCADE,"
                + " image BLOB NOT NULL)");
        Sync.create(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int old, int version) {
        if (old < 2) {
            db.execSQL("ALTER TABLE checks ADD COLUMN route INTEGER NOT NULL DEFAULT 0");
            db.execSQL("DROP INDEX IF EXISTS once_per_run");
            createRunIndex(db);
        }
        if (old < 3) Sync.create(db);
    }

    // Keep old history, but an interrupted pre-1.3 batch cannot prove mobile access.
    private static void createRunIndex(SQLiteDatabase db) {
        db.execSQL("CREATE UNIQUE INDEX once_per_run ON checks(site,planned) WHERE planned>0 AND route<>0");
    }

    static final class Site {
        final long id;
        final String url;
        Site(long id, String url) { this.id = id; this.url = url; }
    }

    static final int UNKNOWN = 0, MOBILE = 1, SKIPPED = 2;

    static final class Entry {
        final long id, site, started, planned, duration, bytes;
        final boolean ok, partial, shot;
        final int code, route;
        final String url, zone, detail, finalUrl, title, sha, preview;
        Entry(Cursor c) {
            id = c.getLong(0); site = c.getLong(1); url = c.getString(2);
            started = c.getLong(3); planned = c.getLong(4); zone = c.getString(5);
            code = c.getInt(6); ok = c.getInt(7) != 0; duration = c.getLong(8);
            detail = c.getString(9); finalUrl = c.getString(10); title = c.getString(11);
            sha = c.getString(12); bytes = c.getLong(13); partial = c.getInt(14) != 0;
            preview = c.getString(15); route = c.getInt(16); shot = c.getInt(17) != 0;
        }
        String network() {
            if (route == MOBILE) return "Мобильная сеть";
            if (route == SKIPPED) return "Нет мобильной сети";
            return "Сеть неизвестна";
        }
        String outcome() {
            if (route == SKIPPED) return "Сайт не проверен";
            if (ok) return "Доступен";
            if (code >= 400) return "Ошибка HTTP";
            return "Не подтверждено";
        }
        String description() {
            String http = code == 0 ? "" : "HTTP " + code;
            if (ok || http.isEmpty() || detail.contains(http)) return detail;
            return http + " · " + detail;
        }
        String shotNote() {
            boolean browser = preview.startsWith("webview:");
            if (shot) return browser ? preview.substring("webview:".length())
                    : "Снимок из версии 1.0. Только HTML без внешних ресурсов.";
            return browser || preview.isEmpty() ? "Снимок удалён по сроку хранения" : preview;
        }
    }

    List<Site> sites() {
        List<Site> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT id,url FROM sites ORDER BY id", null)) {
            while (c.moveToNext()) result.add(new Site(c.getLong(0), c.getString(1)));
        }
        return result;
    }

    boolean hasSites() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM sites LIMIT 1", null)) {
            return c.moveToFirst();
        }
    }

    void add(List<String> urls) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (String url : urls) {
                ContentValues values = new ContentValues();
                values.put("url", url);
                db.insertOrThrow("sites", null, values);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    void remove(Site site) {
        getWritableDatabase().delete("sites", "id=?", args(site.id));
    }

    boolean needsCheck(Site site, long planned) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM sites WHERE id=? AND NOT EXISTS"
                + " (SELECT 1 FROM checks WHERE site=sites.id AND planned=? AND planned>0 AND route<>0)",
                new String[]{Long.toString(site.id), Long.toString(planned)})) {
            return c.moveToFirst();
        }
    }

    // A scheduled job can resume after Android stopped it between two sites.
    void includeSavedChecks(long planned, CheckSummary summary) {
        if (planned == 0) return;
        try (Cursor c = getReadableDatabase().rawQuery("SELECT url, ok, code, detail FROM checks"
                + " WHERE planned=? AND route<>0 AND site IN (SELECT id FROM sites) ORDER BY id", args(planned))) {
            while (c.moveToNext()) summary.add(c.getString(0), c.getInt(1) != 0, c.getInt(2), c.getString(3));
        }
    }

    boolean record(Site site, long planned, long started, String zone, Probe.Result r, byte[] jpeg, String note, int route) {
        return record(site, planned, started, zone, r, jpeg, note, route, null);
    }

    boolean record(Site site, long planned, long started, String zone, Probe.Result r, byte[] jpeg,
                   String note, int route, String session) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (!needsCheck(site, planned)) return false;
            ContentValues v = new ContentValues();
            v.put("site", site.id); v.put("url", site.url); v.put("planned", planned);
            v.put("started", started); v.put("zone", zone);
            v.put("route", route);
            v.put("duration", r.durationMs); v.put("ok", r.ok); v.put("code", r.code);
            v.put("detail", r.detail); v.put("title", r.title); v.put("finalUrl", r.finalUrl);
            v.put("sha", r.sha256); v.put("bytes", r.bytes); v.put("partial", r.truncated);
            v.put("preview", jpeg == null ? note : "webview:" + note);
            long id = db.insertOrThrow("checks", null, v);
            if (session != null) Sync.enqueue(db, session, site.url, planned, started, zone, r, jpeg, note, route);
            if (jpeg != null) {
                ContentValues shot = new ContentValues();
                shot.put("entry", id); shot.put("image", jpeg);
                db.insertOrThrow("shots", null, shot);
                db.execSQL("DELETE FROM shots WHERE entry IN (SELECT entry FROM shots ORDER BY entry DESC LIMIT -1 OFFSET 40)");
            }
            db.execSQL("DELETE FROM checks WHERE id IN (SELECT id FROM checks ORDER BY id DESC LIMIT -1 OFFSET 500)");
            db.setTransactionSuccessful();
            return true;
        } finally { db.endTransaction(); }
    }

    private static String[] args(long id) { return new String[]{Long.toString(id)}; }

    List<Entry> list(boolean latestOnly) {
        String sql = "SELECT c.*, s.entry IS NOT NULL FROM checks c LEFT JOIN shots s ON s.entry=c.id"
                + (latestOnly ? " WHERE c.id IN (SELECT MAX(id) FROM checks GROUP BY site)" : "")
                + " ORDER BY c.id DESC";
        ArrayList<Entry> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(sql, null)) {
            while (c.moveToNext()) result.add(new Entry(c));
        }
        return result;
    }

    byte[] shot(long entry) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT image FROM shots WHERE entry=?", args(entry))) {
            return c.moveToFirst() ? c.getBlob(0) : null;
        }
    }

    void clearHistory() { getWritableDatabase().delete("checks", null, null); }
}
