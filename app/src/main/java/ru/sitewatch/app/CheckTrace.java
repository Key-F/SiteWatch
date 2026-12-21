package ru.sitewatch.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.widget.ScrollView;
import android.widget.TextView;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Short local timeline only. No URLs, identifiers, responses or credentials. */
final class CheckTrace {
    private static final String LOG = "events";
    private static final int LIMIT = 60;
    private static final DateTimeFormatter CLOCK =
            DateTimeFormatter.ofPattern("dd.MM HH:mm:ss", Locale.ROOT);

    private CheckTrace() {}

    static String time(long millis) {
        return CLOCK.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("check_trace", Context.MODE_PRIVATE);
    }

    static synchronized void event(Context c, String text) {
        try {
            SharedPreferences p = prefs(c);
            String log = time(System.currentTimeMillis()) + "  " + text + "\n" + p.getString(LOG, "");
            int end = -1;
            for (int i = 0; i < LIMIT; i++) {
                end = log.indexOf('\n', end + 1);
                if (end < 0) break;
            }
            p.edit().putString(LOG, end < 0 ? log : log.substring(0, end + 1)).apply();
        } catch (RuntimeException ignored) {
            // Diagnostics must never interrupt a check or upload.
        }
    }

    static void show(Activity a) {
        ScrollView scroll = new ScrollView(a);
        TextView view = new TextView(a);
        int dp = Math.round(a.getResources().getDisplayMetrics().density * 20);
        view.setPadding(dp, dp / 2, dp, dp);
        view.setTextSize(14);
        view.setTextIsSelectable(true);
        view.setLineSpacing(0, 1.15f);
        String events = prefs(a).getString(LOG, "");
        view.setText("Время телефона. Последние события сверху.\n\n"
                + (events.isEmpty() ? "Событий пока нет." : events.trim().replace("\n", "\n\n")));
        scroll.addView(view);
        new AlertDialog.Builder(a).setTitle("Диагностика проверок").setView(scroll)
                .setNegativeButton("Закрыть", null).show();
    }
}
