package ru.sitewatch.app;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/** Standalone report. Its only embedded resources are the saved JPEGs. */
final class Report {
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm:ss 'UTC'xxx", Locale.ROOT);

    private static final String HEAD = "<!doctype html><html lang=ru><head><meta charset=utf-8>"
            + "<meta name=viewport content=\"width=device-width, initial-scale=1\">"
            + "<meta http-equiv=Content-Security-Policy content=\"default-src 'none'; "
            + "style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'\">"
            + "<title>Журнал проверок · Пульс сайтов</title><style>"
            + "body{max-width:48rem;margin:auto;padding:1rem;background:#f4f9f8;color:#103E40;"
            + "font:1rem/1.5 system-ui,sans-serif;overflow-wrap:anywhere;font-variant-numeric:tabular-nums}"
            + "header{margin:1rem 0 1.5rem}header strong,summary,.ok{color:#006E64}"
            + "h1{font-size:1.75rem;line-height:1.2;margin:.35rem 0}p,h2{margin:.5rem 0}"
            + "h2{font-size:1.1rem}small,dt,figcaption{color:#476563;font-size:.9em}"
            + ".totals{display:flex;flex-wrap:wrap;gap:.5rem 1.4rem;margin:1rem 0;"
            + "border-block:1px solid #c5dcd8;padding:.8rem 0}"
            + "article{background:white;border:1px solid #d6e5e2;border-radius:1rem;"
            + "padding:1rem 1.25rem;margin:1rem 0}.issue{color:#9e3e1c}"
            + "dl{display:grid;grid-template-columns:9rem minmax(0,1fr);gap:.4rem 1rem;margin:.75rem 0}"
            + "dd,figure{margin:0}code{font-size:.92em;word-break:break-all}"
            + "summary{cursor:pointer;font-weight:600;padding:.5rem 0}"
            + "img{display:block;width:100%;max-width:24rem;border:1px solid #d6e5e2;margin:.5rem auto}"
            + "@media screen and (max-width:35rem){body{padding:.75rem}article{padding:1rem}"
            + "dl{display:block}dd{margin-bottom:.55rem}}"
            + "@media print{body{padding:0;background:white;font-size:10pt;max-width:none}"
            + "header{margin:0 0 1em}article{break-inside:avoid;padding:1em;border-radius:0}"
            + "img{max-width:6cm}details:not([open]) summary{display:none}}"
            + "</style></head><body><header><strong>Пульс сайтов</strong><h1>Журнал проверок</h1>";

    private Report() {}

    static void write(OutputStream output, Store db) throws IOException {
        List<Store.Entry> entries = db.list(false);
        int successes = 0;
        for (Store.Entry e : entries) if (e.ok) successes++;
        Writer w = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        ZoneId zone = ZoneId.systemDefault();
        w.write(HEAD);
        w.write("<small>Сформирован " + time(System.currentTimeMillis(), zone) + " · "
                + escape(zone.getId()) + "</small>");
        w.write("<div class=totals><span>Всего проверок <b>" + entries.size()
                + "</b></span><span>Успешных <b>" + successes
                + "</b></span><span>Без подтверждения <b>" + (entries.size() - successes)
                + "</b></span></div>");
        w.write("<p>Успешная проверка означает, что приложение получило ответ HTTP 2xx "
                + "и прочитало данные в пределах лимита. Вход в личный кабинет "
                + "и работу функций сайта приложение не проверяет. Снимки WebView сделаны "
                + "при отдельном открытии страницы. Хеш относится к первому HTTP-ответу.</p></header><main>");
        if (entries.isEmpty()) w.write("<p>В журнале пока нет записей.</p>");
        for (Store.Entry e : entries) {
            writeEntry(w, db, e);
        }
        w.write("</main></body></html>");
        w.flush();
    }

    private static void writeEntry(Writer w, Store db, Store.Entry e) throws IOException {
        ZoneId zone;
        try {
            zone = ZoneId.of(e.zone);
        } catch (DateTimeException unknown) {
            // A saved zone ID might no longer be present after a timezone database update.
            zone = ZoneOffset.UTC;
        }
        w.write("<article><small>Проверка № " + e.id + " · " + escape(zone.getId()) + "</small>");
        w.write("<h2><bdi>" + escape(e.url) + "</bdi></h2>");
        w.write("<p><strong class=" + (e.ok ? "ok" : "issue") + ">" + escape(e.outcome())
                + "</strong> · " + escape(e.description()) + "</p><dl>");
        field(w, "Сеть", e.network());
        field(w, e.route == Store.SKIPPED ? "Время попытки" : "Начало запроса", time(e.started, zone));
        field(w, "По плану", e.planned > 0 ? time(e.planned, zone) : "Ручной запуск");
        if (e.route != Store.SKIPPED) field(w, "Длительность", e.duration + " мс");
        if (!e.finalUrl.isEmpty() && !e.url.equals(e.finalUrl)) field(w, "Итоговый адрес", e.finalUrl);
        if (!e.title.isEmpty()) field(w, "Заголовок", e.title);
        if (!e.sha.isEmpty()) {
            field(w, "Прочитано", e.bytes + " байт" + (e.partial ? " · достигнут лимит" : ""));
            w.write("<dt>SHA-256 " + (e.partial ? "фрагмента" : "ответа")
                    + "</dt><dd><code>" + escape(e.sha) + "</code></dd>");
        }
        // A new check can evict an old snapshot while an export is in progress.
        byte[] image = e.shot ? db.shot(e.id) : null;
        if (image == null) {
            field(w, "Снимок", e.shot ? "Снимок недоступен" : e.shotNote());
            w.write("</dl>");
        } else {
            w.write("</dl><details><summary>Снимок страницы</summary><figure><figcaption>"
                    + escape(e.shotNote()) + "</figcaption><img loading=lazy "
                    + "alt=\"Верхняя часть страницы\" src=\"data:image/jpeg;base64,");
            w.write(Base64.getEncoder().encodeToString(image));
            w.write("\"></figure></details>");
        }
        w.write("</article>\n");
    }

    private static void field(Writer w, String label, String value) throws IOException {
        w.write("<dt>" + label + "</dt><dd><bdi>" + escape(value) + "</bdi></dd>");
    }

    private static String time(long millis, ZoneId zone) {
        return TIME.format(Instant.ofEpochMilli(millis).atZone(zone));
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
