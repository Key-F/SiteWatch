package ru.sitewatch.app;

import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.content.Intent;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class MainActivity extends Screen {
    static final Locale RU = new Locale("ru");
    static final String[] TABS = {"Сайты", "Журнал", "Расписание"};
    static final int[] ICONS = {R.drawable.ic_globe, R.drawable.ic_clock, R.drawable.ic_calendar};
    static final int EXPORT = 40;
    private static final int REQUEST_NOTIFICATIONS = 41;
    private ScrollView scroll;
    private LinearLayout body, nav;
    private Store db;
    private int tab, limit = 30;
    private boolean schedulerError;
    private Store.Entry detail;
    private Store.Site selected;
    private int previousScroll;
    private final MonitorPanel monitor = new MonitorPanel(this);
    private String pendingCode;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        db = Store.get(this);
        ResultNotifications.prepare(this);
        if (state == null) {
            pendingCode = monitor.readLink(getIntent());
            if (pendingCode != null) tab = 2;
            else if (ResultNotifications.HISTORY.equals(getIntent().getAction())) tab = 1;
        }
        if (state != null) {
            tab = state.getInt("tab");
            limit = state.getInt("limit", 30);
            long id = state.getLong("site");
            if (id > 0) for (Store.Site s : db.sites()) if (s.id == id) selected = s;
            id = state.getLong("entry");
            if (id > 0) for (Store.Entry e : db.list(false)) if (e.id == id) detail = e;
        }
        LinearLayout root = group(false);
        root.setBackgroundColor(PAPER);
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener((v, bars) -> {
                android.graphics.Insets in = bars.getInsets(android.view.WindowInsets.Type.systemBars()
                        | android.view.WindowInsets.Type.displayCutout());
                v.setPadding(in.left, in.top, in.right, in.bottom);
                return bars;
            });
        }
        scroll = put(root, new ScrollView(this), MATCH, 0, 0, 0, 1);
        scroll.setVerticalScrollBarEnabled(false);
        body = group(false);
        scroll.addView(body, MATCH, WRAP);
        int width = getResources().getConfiguration().screenWidthDp;
        int inset = dp(Math.max(18, (width - 560) / 2));
        body.setPadding(inset, dp(18), inset, dp(30));
        divider(root, 0);
        nav = line(root, group(true), 0);
        nav.setBackgroundColor(WHITE);
        pad(nav, 4, 5);
        setContentView(root);
        if (state != null) scroll.post(() -> scroll.scrollTo(0, state.getInt("scroll")));
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        pendingCode = monitor.readLink(intent);
        if (pendingCode != null) go(2);
        else if (ResultNotifications.HISTORY.equals(intent.getAction())) {
            monitor.dismiss();
            go(1);
        }
    }

    @Override public void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("tab", tab);
        state.putInt("limit", limit);
        state.putInt("scroll", scroll.getScrollY());
        if (selected != null) state.putLong("site", selected.id);
        if (detail != null) state.putLong("entry", detail.id);
    }

    @Override public void onResume() {
        super.onResume();
        CheckTrace.event(this, "Приложение на экране");
        schedulerError = !Scheduler.sync(this, false);
        Runner.listener = () -> { if (!inDetail() && tab != 2) render(); };
        Sync.listener = monitor::refresh;
        render();
        if (ResultNotifications.permissionMissing(this)
                && !getPreferences(MODE_PRIVATE).getBoolean("notificationsAsked", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notificationsAsked", true).apply();
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
        } else showPendingCode();
    }

    private void showPendingCode() {
        if (pendingCode == null || isFinishing() || isDestroyed()) return;
        String code = pendingCode;
        pendingCode = null;
        monitor.open(code);
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code == REQUEST_NOTIFICATIONS) {
            render();
            showPendingCode();
        }
    }

    private void notificationSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        } catch (android.content.ActivityNotFoundException missing) {
            toast("Откройте настройки уведомлений приложения в Android");
        }
    }

    @Override public void onPause() {
        Runner.listener = null;
        Sync.listener = null;
        super.onPause();
    }

    @Override public void onDestroy() {
        monitor.dismiss();
        super.onDestroy();
    }

    private boolean inDetail() { return selected != null || detail != null; }

    @Override public void onBackPressed() {
        if (inDetail()) {
            go(tab);
            scroll.post(() -> scroll.scrollTo(0, previousScroll));
        } else if (tab != 0) go(0);
        else super.onBackPressed();
    }

    private void go(int index) {
        selected = null; detail = null;
        if (tab != index) limit = 30;
        tab = index;
        render();
        scroll.scrollTo(0, 0);
    }

    private void open(Store.Site site, Store.Entry entry) {
        previousScroll = scroll.getScrollY();
        selected = site;
        detail = entry;
        render();
        scroll.scrollTo(0, 0);
    }

    private void render() {
        monitor.detach();
        body.removeAllViews();
        nav.removeAllViews();
        LinearLayout header = line(body, group(true), 0);
        if (inDetail()) {
            iconButton(header, R.drawable.ic_back, "Назад", INK, this::onBackPressed);
        } else if (tab == 0) {
            ImageView logo = put(header, symbol(R.drawable.ic_pulse, MINT), 34, 34, 0, 0, 0);
            logo.setBackground(shape(DEEP, 11)); pad(logo, 5, 5);
        }
        String title = inDetail() ? (detail == null ? "Сайт" : "Результат") : tab == 0 ? "Пульс сайтов" : TABS[tab];
        flex(header, label(title, 23, INK, true), !inDetail() && tab == 0 ? 10 : 0);
        if (selected != null) iconButton(header, R.drawable.ic_trash, "Удалить сайт", BAD, this::remove);
        else if (!inDetail() && tab == 1) iconButton(header, R.drawable.ic_download, "Сохранить отчёт", GREEN, this::export);
        else if (!inDetail()) iconButton(header, R.drawable.ic_info, "О проверках", MUTED, this::about);
        for (int i = 0; i < 3; i++) {
            int index = i;
            int color = i == tab ? GREEN : MUTED;
            LinearLayout b = flex(nav, group(false), 0);
            b.setGravity(Gravity.CENTER_HORIZONTAL);
            pad(b, 0, 3);
            ImageView icon = put(b, symbol(ICONS[i], color), 58, 31, 0, 0, 0);
            pad(icon, 0, 5);
            if (i == tab) icon.setBackground(shape(TINT, 18));
            put(b, label(TABS[i], 12, color, i == tab), WRAP, WRAP, 0, 3, 0);
            b.setSelected(i == tab);
            tap(b, 16, () -> go(index));
        }
        if (schedulerError) {
            text(body, "Android не принял расписание. Нажмите здесь, чтобы повторить.", 15, BAD, true, 12)
                    .setOnClickListener(v -> { schedulerError = !Scheduler.sync(this, true); render(); });
        }
        if (Runner.error != null) text(body, Runner.error, 15, BAD, false, 12);
        if (inDetail()) showEntry();
        else if (tab == 0) home();
        else if (tab == 1) history();
        else settings();
    }

    private static String date(long at, String zone, String pattern) {
        return DateTimeFormatter.ofPattern(pattern, RU).withZone(ZoneId.of(zone)).format(Instant.ofEpochMilli(at));
    }

    private void home() {
        List<Store.Site> sites = db.sites();
        Map<Long, Store.Entry> latest = new HashMap<>();
        for (Store.Entry e : db.list(true)) latest.put(e.site, e);
        int ok = 0, seen = 0, skipped = 0;
        for (Store.Site s : sites) {
            Store.Entry e = latest.get(s.id);
            if (e == null || e.route == Store.UNKNOWN) continue;
            if (e.route == Store.SKIPPED) skipped++;
            else { seen++; if (e.ok) ok++; }
        }
        Plan plan = Scheduler.read(this);
        LinearLayout hero = line(body, group(false), 14);
        hero.setBackground(shape(DEEP, 23));
        pad(hero, 19, 20);
        LinearLayout top = line(hero, group(true), 0);
        TextView cap = flex(top, label("ТОЛЬКО МОБИЛЬНАЯ СЕТЬ", 11, MINT, true), 0);
        cap.setLetterSpacing(0.1f);
        put(top, symbol(R.drawable.ic_pulse, MINT), 28, 24, 6, 0, 0);
        String status = seen == 0 ? (skipped > 0 ? "Нет связи по SIM" : "Нет проверок по SIM")
                : "Доступно " + ok + " из " + seen;
        if (sites.isEmpty()) status = "Нет сайтов";
        text(hero, status, 28, WHITE, true, 6);
        if (skipped > 0) {
            text(hero, "Без мобильной сети пропущено — " + skipped, 14, MINT, false, 5);
        }
        if (seen > 0 && seen + skipped < sites.size()) {
            text(hero, "Ещё не проверено — " + (sites.size() - seen - skipped), 14, MINT, false, 5);
        }
        String schedule = plan.summary();
        LinearLayout when = line(hero, group(true), 14);
        put(when, symbol(R.drawable.ic_calendar, MINT), 18, 18, 0, 0, 0);
        flex(when, label(schedule, 15, WHITE, true), 8);
        put(when, symbol(R.drawable.ic_arrow, MINT), 18, 18, 5, 0, 0);
        tap(when, 8, () -> go(2));
        long due = Scheduler.due(this);
        if (sites.isEmpty()) {
            text(hero, "Добавьте адрес, чтобы начать проверку.", 14, WHITE, false, 9);
        } else {
            if (plan.enabled && due != 0 && !schedulerError) {
                String message = due <= System.currentTimeMillis() ? "Ожидаем запуск Android"
                        : "Следующая проверка — " + date(due, ZoneId.systemDefault().getId(), "d MMMM в HH:mm");
                text(hero, message, 14, 0xffc2dcda, false, 8);
            } else if (!plan.enabled) {
                text(hero, "Включите фоновую проверку один раз. Дальше приложение всё сделает само.", 14, 0xffc2dcda, false, 9);
                line(hero, button("Включить расписание", R.drawable.ic_calendar, MINT, DEEP, () -> {
                    plan.enabled = true;
                    save(plan);
                }), 16);
            }
            boolean busy = Runner.active > 0;
            LinearLayout run = button(busy ? "Проверяем через SIM…" : "Проверить сейчас", R.drawable.ic_refresh,
                    plan.enabled ? MINT : DEEP, plan.enabled ? DEEP : WHITE,
                    () -> { if (Runner.active == 0) Runner.start(this, 0, done -> {}); });
            if (busy) { run.setEnabled(false); run.setAlpha(.75f); }
            line(hero, run, plan.enabled ? 16 : 4);
            text(hero, "Используется мобильный трафик даже при включённом Wi‑Fi.", 13, 0xffc2dcda, false, 10);
        }
        LinearLayout row = line(body, group(true), 17);
        flex(row, label("Мои сайты", 20, INK, true), 0);
        put(row, button("Добавить", R.drawable.ic_plus, PAPER, GREEN, this::addSites), WRAP, WRAP, 0, 0, 0);
        for (Store.Site site : sites) {
            Store.Entry entry = latest.get(site.id);
            siteCard(site, entry);
        }
        text(body, "Нажмите на сайт, чтобы посмотреть результат или удалить адрес из списка.", 13, MUTED, false, 16)
                .setVisibility(sites.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void siteCard(Store.Site site, Store.Entry e) {
        String url = site != null ? site.url : e.url;
        LinearLayout card = panel(body, 9);
        LinearLayout row = line(card, group(true), 0);
        int color = e == null ? MUTED : e.ok ? GREEN : BAD;
        int icon = e == null ? R.drawable.ic_globe : e.ok ? R.drawable.ic_check : R.drawable.ic_close;
        ImageView mark = put(row, symbol(icon, color), 36, 36, 0, 0, 0);
        mark.setBackground(shape(e == null ? PAPER : e.ok ? TINT : ROSE, 18));
        pad(mark, 8, 8);
        LinearLayout box = flex(row, group(false), 12);
        String name = url.replaceFirst("^https://", "").replaceFirst("/$", "");
        TextView heading = text(box, name, 16, INK, true, 0);
        heading.setMaxLines(2); heading.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        if (e == null) {
            text(box, "Ещё не проверяли", 14, MUTED, false, 4);
        } else {
            text(box, e.ok ? "Доступен  ·  HTTP " + e.code : e.description(), 14, color, true, 4);
            String at = date(e.started, e.zone, site == null ? "HH:mm:ss" : "d MMM, HH:mm");
            String info = site == null ? (e.planned > 0 ? "По плану" : "Вручную") : e.duration + " мс";
            if (e.route == Store.UNKNOWN) info = e.network();
            else if (e.route == Store.SKIPPED) info = "Пропущено";
            else info += "  ·  SIM";
            text(box, at + "  ·  " + info, 13, MUTED, false, 5);
        }
        if (e != null && e.shot) put(row, symbol(R.drawable.ic_picture, MUTED), 17, 17, 4, 0, 0);
        put(row, symbol(R.drawable.ic_arrow, MUTED), 18, 18, 5, 0, 0);
        tap(card, 18, () -> open(site, e));
    }

    private void history() {
        List<Store.Entry> entries = db.list(false);
        if (entries.isEmpty()) {
            LinearLayout empty = panel(body, 20);
            text(empty, "Журнал пока пуст", 20, INK, true, 0);
            text(empty, "Здесь будут дата, время и результат каждого запроса. Для первой записи запустите проверку на вкладке «Сайты».", 15, MUTED, false, 9);
            line(empty, button("К сайтам", R.drawable.ic_globe, TINT, GREEN, () -> go(0)), 18);
            return;
        }
        text(body, "Нажмите на запись, чтобы посмотреть подробности и снимок. Кнопка вверху сохраняет весь журнал в файл.", 14, MUTED, false, 11);
        String day = null;
        for (int i = 0; i < Math.min(limit, entries.size()); i++) {
            Store.Entry e = entries.get(i);
            String current = date(e.started, e.zone, "d MMMM yyyy");
            if (!current.equals(day)) text(body, current, 16, INK, true, 22);
            day = current;
            siteCard(null, e);
        }
        if (entries.size() > limit) {
            line(body, button("Показать ещё", 0, WHITE, GREEN, () -> { limit += 30; render(); }), 13);
        }
        line(body, button("Сохранить отчёт", R.drawable.ic_download, TINT, GREEN, this::export), 16);
        text(body, "На телефоне хранятся последние 500 записей и 40 снимков.", 13, MUTED, false, 14);
        line(body, button("Очистить журнал", R.drawable.ic_trash, PAPER, BAD, () ->
                new AlertDialog.Builder(this).setTitle("Очистить журнал?")
                    .setMessage("Все записи и снимки из журнала на телефоне будут удалены. Список сайтов и расписание сохранятся."
                            + (Sync.state(this).paired ? "\n\nДанные на felgon.ru и очередь отправки сохранятся." : ""))
                    .setNegativeButton("Отмена", null).setPositiveButton("Удалить", (dialog, id) -> {
                        db.clearHistory();
                        render();
                    }).show()), 9);
    }

    private void field(LinearLayout card, String key, String value) {
        text(card, key, 13, MUTED, false, 14);
        text(card, value, 16, INK, false, 4).setTextIsSelectable(true);
    }

    private void showEntry() {
        Store.Entry e = detail;
        String url = selected != null ? selected.url : e.url;
        text(body, url, 19, INK, true, 14).setTextIsSelectable(true);
        if (e == null) {
            text(body, "Проверок пока нет. Для ручного запуска вернитесь к списку и нажмите «Проверить сейчас».", 15, MUTED, false, 14);
            return;
        }
        LinearLayout card = panel(body, 18);
        text(card, e.outcome(), 21, e.ok ? GREEN : BAD, true, 0);
        text(card, e.description() + (e.route == Store.SKIPPED ? "" : "  ·  " + e.duration + " мс"), 15, INK, false, 6);
        divider(card, 14);
        String stamp = "dd.MM.yyyy, HH:mm:ss";
        field(card, "Сеть", e.network());
        field(card, (e.route == Store.SKIPPED ? "Время попытки · " : "Начало запроса · ") + e.zone, date(e.started, e.zone, stamp));
        if (e.planned > 0) field(card, "По расписанию", date(e.planned, e.zone, stamp));
        else field(card, "Запуск", "Вручную");
        if (!e.title.isEmpty()) field(card, "Заголовок страницы", e.title);
        if (!e.finalUrl.equals(e.url)) field(card, "Адрес после перехода", e.finalUrl);
        if (!e.sha.isEmpty()) {
            field(card, "Прочитано", e.bytes + " байт" + (e.partial ? " · достигнут лимит" : ""));
            field(card, e.partial ? "SHA-256 фрагмента" : "SHA-256 ответа", e.sha);
        }
        LinearLayout image = panel(body, 14);
        text(image, "Снимок страницы", 18, INK, true, 0);
        byte[] bytes = e.shot ? db.shot(e.id) : null;
        text(image, e.shot && bytes == null ? "Снимок больше не хранится" : e.shotNote(), 14, MUTED, false, 7);
        if (bytes != null) {
            ImageView preview = line(image, new ImageView(this), 12);
            preview.setAdjustViewBounds(true);
            preview.setContentDescription("Верхняя часть страницы " + e.url);
            preview.setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.length));
        }
    }

    private void settings() {
        Plan p = Scheduler.read(this);
        LinearLayout tile = panel(body, 16);
        Switch background = line(tile, new Switch(this), 0);
        background.setText("Проверять в фоне");
        background.setTextSize(17); background.setTextColor(INK);
        background.setMinHeight(dp(44)); background.setSwitchPadding(dp(10));
        background.setChecked(p.enabled);
        background.setOnCheckedChangeListener((btn, enabled) -> { p.enabled = enabled; save(p); });
        String zone = ZoneId.systemDefault().getId();
        String timing = "Время телефона · " + zone;
        if (p.enabled && !db.hasSites()) timing = "Добавьте хотя бы один сайт.";
        text(tile, timing, 14, MUTED, false, 5);
        monitor.attach(body);
        LinearLayout alerts = panel(body, 12);
        LinearLayout status = line(alerts, group(true), 0);
        flex(status, label("Уведомления", 17, INK, true), 0);
        boolean alertsOn = ResultNotifications.enabled(this);
        put(status, label(alertsOn ? "Включены" : "Выключены", 14, alertsOn ? GREEN : BAD, true),
                WRAP, WRAP, 6, 0, 0);
        put(status, symbol(R.drawable.ic_arrow, MUTED), 18, 18, 5, 0, 0);
        text(alerts, alertsOn ? "После каждой проверки придёт один итог по всем сайтам."
                : "Нажмите, чтобы разрешить уведомления о результатах в настройках Android.", 14, MUTED, false, 7);
        tap(alerts, 18, this::notificationSettings);
        LinearLayout battery = panel(body, 12);
        LinearLayout batteryRow = line(battery, group(true), 0);
        flex(batteryRow, label("Работа в фоне", 17, INK, true), 0);
        put(batteryRow, symbol(R.drawable.ic_arrow, MUTED), 18, 18, 5, 0, 0);
        text(battery, BatteryGuide.hint(this), 14, MUTED, false, 7);
        tap(battery, 18, () -> BatteryGuide.show(this));
        line(battery, button("Диагностика проверок", R.drawable.ic_clock, PAPER, GREEN,
                () -> CheckTrace.show(this)), 10);
        LinearLayout network = panel(body, 12);
        text(network, "Только мобильная сеть", 17, INK, true, 0);
        text(network, "Для сайтов и снимков используется SIM, выбранная в Android для интернета. Wi‑Fi можно оставить включённым. Без мобильной сети в журнале появится пропуск. VPN может блокировать прямое подключение.", 14, MUTED, false, 7);
        text(body, "Дни и время", 19, INK, true, 22);
        text(body, "«+» добавляет ещё одну проверку. Нажмите на время, чтобы изменить или удалить его.", 14, MUTED, false, 7);
        LinearLayout week = panel(body, 12);
        pad(week, 12, 6);
        for (int i = 0; i < 7; i++) {
            if (i > 0) divider(week, 0);
            new DayRow(week, p, i);
        }
        LinearLayout shots = panel(body, 16);
        Switch preview = line(shots, new Switch(this), 0);
        preview.setText("Снимки страниц"); preview.setTextColor(INK);
        preview.setTextSize(17); preview.setMinHeight(dp(44)); preview.setSwitchPadding(dp(10));
        preview.setChecked(p.shots);
        preview.setOnCheckedChangeListener((btn, enabled) -> { p.shots = enabled; save(p); });
        text(shots, "После успешной проверки WebView отдельно откроет страницу с картинками, стилями и JavaScript. Это увеличит расход трафика. Сохраняется первый экран страницы.", 14, MUTED, false, 6);
        text(body, "Изменения сохраняются сразу. В режиме энергосбережения Android может отложить проверку.", 14, MUTED, false, 16);
    }

    /** Keep the checkbox, sibling days and switches attached when a time changes. */
    private final class DayRow {
        private final Plan plan;
        private final int day;
        private final CheckBox check;
        private final LinearLayout slots;

        DayRow(LinearLayout week, Plan plan, int day) {
            this.plan = plan;
            this.day = day;
            LinearLayout row = line(week, group(true), 0);
            row.setGravity(Gravity.TOP);
            pad(row, 0, 4);
            check = flex(row, new CheckBox(MainActivity.this), 0);
            check.setText(Plan.FULL[day]);
            check.setTextSize(15);
            check.setMinHeight(dp(48));
            check.setOnClickListener(v -> {
                if (!check.isChecked() && Integer.bitCount(plan.days) == 1) {
                    check.setChecked(true);
                    toast("Оставьте хотя бы один день или выключите фоновую проверку");
                    return;
                }
                if (check.isChecked()) plan.days |= 1 << day;
                else plan.days &= ~(1 << day);
                updateSelection();
                save(plan);
            });
            slots = put(row, group(false), WRAP, WRAP, 2, 0, 0);
            iconButton(row, R.drawable.ic_plus, Plan.FULL[day] + ", добавить время", GREEN,
                    () -> edit(-1));
            updateTimes();
        }

        private void updateTimes() {
            slots.removeAllViews();
            for (int minute : plan.times(day)) {
                TextView time = line(slots, label(Plan.time(minute), 16, GREEN, true),
                        slots.getChildCount() == 0 ? 0 : 5);
                time.setGravity(Gravity.CENTER);
                time.setMinHeight(dp(48));
                time.setContentDescription(Plan.FULL[day] + ", изменить время " + time.getText());
                tap(time, 12, () -> edit(minute));
            }
            updateSelection();
        }

        private void updateSelection() {
            boolean on = plan.selected(day);
            check.setChecked(on);
            check.setTextColor(on ? INK : MUTED);
            for (int i = 0; i < slots.getChildCount(); i++) {
                TextView time = (TextView) slots.getChildAt(i);
                time.setTextColor(on ? GREEN : MUTED);
                time.setBackground(shape(on ? TINT : PAPER, 12));
                pad(time, 12, 9);
            }
        }

        private void edit(int old) {
            int[] values = plan.times(day);
            int initial = old;
            if (initial < 0) {
                initial = (values[values.length - 1] + 60) % 1440;
                if (values.length == 1440) { toast("Все минуты дня уже выбраны"); return; }
                while (java.util.Arrays.binarySearch(values, initial) >= 0) initial = (initial + 1) % 1440;
            }
            TimePickerDialog picker = new TimePickerDialog(MainActivity.this, (view, hour, minute) -> {
                int next = hour * 60 + minute;
                boolean valid = old < 0 ? plan.addTime(day, next) : plan.changeTime(day, old, next);
                if (!valid) { toast("На " + Plan.time(next) + " уже назначена проверка"); return; }
                plan.days |= 1 << day;
                updateTimes();
                save(plan);
            }, initial / 60, initial % 60, true);
            if (old >= 0 && values.length > 1) {
                picker.setButton(AlertDialog.BUTTON_NEUTRAL, "Удалить", (dialog, which) -> {
                    if (plan.removeTime(day, old)) {
                        updateTimes();
                        save(plan);
                    }
                });
            }
            picker.show();
        }
    }

    private void save(Plan plan) {
        boolean previousError = schedulerError;
        schedulerError = !Scheduler.save(this, plan);
        if (tab != 2 || schedulerError != previousError) render();
        if (schedulerError) toast("Не удалось запланировать проверку");
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }

    private void addSites() {
        LinearLayout form = group(false);
        pad(form, 22, 10);
        text(form, "По одному адресу в строке. Без паролей и кодов доступа. По умолчанию используется HTTPS.", 14, MUTED, false, 0);
        EditText input = line(form, new EditText(this), 10);
        input.setHint("example.org\nhttps://example.org/page");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setMinLines(2); input.setMaxLines(5);
        input.setTextSize(16);
        AlertDialog alert = new AlertDialog.Builder(this).setTitle("Добавить сайты").setView(form)
                .setPositiveButton("Добавить", null).setNegativeButton("Отмена", null).create();
        alert.setOnShowListener(unused -> alert.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            Set<String> seen = new HashSet<>();
            for (Store.Site site : db.sites()) seen.add(site.url);
            List<String> urls = new ArrayList<>();
            int number = 0;
            try {
                for (String line : input.getText().toString().split("\\r?\\n")) {
                    number++;
                    if (line.trim().isEmpty()) continue;
                    String url = Probe.normalize(line);
                    if (url.length() > 4096) throw new IllegalArgumentException("Адрес слишком длинный");
                    if (!seen.add(url)) throw new IllegalArgumentException("Этот адрес уже есть");
                    urls.add(url);
                }
                if (urls.isEmpty()) throw new IllegalArgumentException("Введите адрес сайта");
                db.add(urls);
            } catch (IllegalArgumentException ex) {
                input.setError("Строка " + number + ". " + ex.getMessage());
                return;
            } catch (android.database.SQLException ex) {
                input.setError("Не удалось сохранить адреса. Проверьте свободное место.");
                return;
            }
            schedulerError = !Scheduler.sync(this, false);
            alert.dismiss();
            render();
        }));
        input.requestFocus();
        alert.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        alert.show();
    }

    private void remove() {
        Store.Site site = selected;
        new AlertDialog.Builder(this).setTitle("Удалить сайт?")
            .setMessage(site.url + "\n\nНовых проверок по этому адресу не будет. Старые записи останутся в журнале.")
            .setNegativeButton("Отмена", null).setPositiveButton("Удалить", (dialog, id) -> {
                db.remove(site);
                schedulerError = !Scheduler.sync(this, false);
                go(0);
            }).show();
    }

    private void about() {
        new AlertDialog.Builder(this).setTitle("Как работает проверка")
            .setMessage("Приложение открывает страницы через SIM для интернета, даже при подключении к Wi‑Fi. Если мобильной сети нет, сайты остаются непроверенными. Ответ HTTP 2xx после переходов означает, что ресурс ответил успешно. Вход в аккаунт и работу функций сайта приложение не проверяет.\n\n"
                    + "Если телефон спит, Android может перенести запуск. Проверьте раздел «Расписание → Работа в фоне». После принудительной остановки откройте приложение снова.\n\n"
                    + "Для снимка встроенный браузер повторно открывает страницу и загружает картинки, стили, шрифты и скрипты. Некоторые элементы могут не загрузиться. Экран телефона не снимается. Отключить снимки можно в расписании.\n\n"
                    + "Журнал хранится на телефоне. Его можно сохранить в HTML на вкладке «Журнал». Если подключить общий мониторинг в расписании, приложение также отправит на felgon.ru список сайтов, расписание, новые результаты и снимки. Для отправки может использоваться Wi‑Fi.")
            .setPositiveButton("Понятно", null).show();
    }

    private void export() {
        if (db.list(false).isEmpty()) { toast("В журнале пока нет записей"); return; }
        Intent choose = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("text/html")
                .putExtra(Intent.EXTRA_TITLE, "SiteWatch-" + LocalDate.now() + ".html");
        try { startActivityForResult(choose, EXPORT); }
        catch (android.content.ActivityNotFoundException ex) { toast("Нет приложения для выбора места сохранения"); }
    }

    @Override public void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != EXPORT || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        new Thread(() -> {
            try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new java.io.IOException();
                Report.write(out, db);
            } catch (Exception ex) {
                runOnUiThread(() -> toast("Не удалось записать отчёт. Выберите другую папку."));
                return;
            }
            runOnUiThread(() -> toast("Отчёт сохранён"));
        }, "export").start();
    }
}
