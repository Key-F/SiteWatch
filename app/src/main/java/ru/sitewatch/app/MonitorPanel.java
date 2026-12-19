package ru.sitewatch.app;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import static ru.sitewatch.app.Screen.*;

/** Optional sharing. An incoming link can only fill in the code in the consent dialog. */
final class MonitorPanel {
    private static final String LINK = "sitewatch://pair?code=";
    private static final String TITLE = "Общий мониторинг";
    private static final String SETTINGS = "Сайты и расписание можно менять только на этом телефоне.";
    private final MainActivity a;
    private TextView status, info;
    private AlertDialog popup;
    private boolean pairing;

    MonitorPanel(MainActivity activity) { a = activity; }

    /** null for other intents, empty for an invalid link, otherwise a single code. */
    String readLink(Intent intent) {
        Uri uri = intent.getData();
        if (!Intent.ACTION_VIEW.equals(intent.getAction()) || uri == null
                || (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
                || !"sitewatch".equals(uri.getScheme()) || !"pair".equals(uri.getHost())) return null;
        a.setIntent(new Intent(a, MainActivity.class).setAction(Intent.ACTION_MAIN));
        String link = uri.toString();
        if (!link.startsWith(LINK) || link.length() != LINK.length() + 12) return "";
        String code = link.substring(LINK.length());
        return code.matches("[A-Z0-9]{12}") ? code : "";
    }

    void attach(LinearLayout parent) {
        LinearLayout tile = a.panel(parent, 12);
        LinearLayout row = a.line(tile, a.group(true), 0);
        a.flex(row, a.label(TITLE, 17, INK, true), 0);
        a.put(row, a.symbol(R.drawable.ic_arrow, MUTED), 18, 18, 5, 0, 0);
        status = a.text(tile, "", 14, GREEN, true, 7);
        info = a.text(tile, "", 14, MUTED, false, 5);
        a.tap(tile, 18, () -> open(null));
        refresh();
    }

    void detach() { status = info = null; }

    // Refresh only this card so that background uploads never interrupt the time picker.
    void refresh() {
        if (status == null) return;
        Sync.State s = Sync.state(a);
        boolean problem = s.reauth || !TextUtils.isEmpty(s.error);
        status.setTextColor(problem ? BAD : GREEN);
        if (s.disconnecting) {
            status.setText("Отправка остановлена");
            info.setText("Отключение на felgon.ru завершится при появлении сети.");
        } else if (s.reauth) {
            status.setText("Доступ отозван");
            info.setText("Получите новый код на felgon.ru и введите его здесь.");
        } else if (s.paired) {
            status.setText(problem ? "Не удалось отправить данные" : "Подключено к felgon.ru");
            info.setText(value(s.operator) + "  ·  " + value(s.location) + "\n"
                    + (TextUtils.isEmpty(s.label) ? "" : s.label + "\n") + queue(s));
        } else {
            status.setText("Подключить телефон");
            info.setText("Введите код с felgon.ru или отсканируйте QR-код камерой телефона.");
        }
    }

    private static String value(String text) {
        return TextUtils.isEmpty(text) ? "—" : text;
    }

    private static String queue(Sync.State s) {
        String sent = s.lastSent <= 0 ? "" : "\nПоследняя отправка — "
                + DateTimeFormatter.ofPattern("d MMM, HH:mm", MainActivity.RU)
                .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(s.lastSent));
        return "Отчётов в очереди — " + s.pending + sent;
    }

    void open(String code) {
        if (pairing) return;
        dismiss();
        Sync.State s = Sync.state(a);
        if (!s.paired || (s.reauth && code != null)) consent(code);
        else details(s, code != null);
    }

    void dismiss() {
        if (popup != null) popup.dismiss();
        popup = null;
    }

    private void details(Sync.State s, boolean fromLink) {
        String identity = "Оператор — " + value(s.operator) + "\nЛокация — " + value(s.location)
                + "\nМетка — " + value(s.label);
        String message;
        if (s.disconnecting) {
            message = "Отправка остановлена. Телефон сообщит об отключении, когда появится сеть. "
                    + "До этого можно отключить телефон на felgon.ru.";
        } else if (s.reauth) {
            message = "Доступ отозван. Получите новый код на felgon.ru и введите его здесь.";
        } else {
            message = (fromLink ? "Телефон уже подключён. Чтобы сменить привязку, сначала отвяжите его.\n\n" : "")
                    + queue(s) + (TextUtils.isEmpty(s.error) ? "" : "\n" + s.error)
                    + "\n\n" + SETTINGS + " Новые результаты и включённые в отчёт снимки отправляются на felgon.ru "
                    + "через доступную сеть, включая Wi‑Fi.";
        }
        AlertDialog.Builder guide = new AlertDialog.Builder(a).setTitle(TITLE)
                .setMessage(identity + "\n\n" + message)
                .setNegativeButton("Закрыть", null);
        if (!s.disconnecting) guide.setNeutralButton("Отвязать", (d, id) -> confirmUnpair());
        if (s.reauth && !s.disconnecting) {
            guide.setPositiveButton("Новый код", (d, id) -> consent(null));
        } else if (s.disconnecting || s.pending > 0 || !TextUtils.isEmpty(s.error)) {
            guide.setPositiveButton("Повторить", (d, id) -> Sync.retry(a));
        }
        popup = guide.show();
    }

    private void confirmUnpair() {
        popup = new AlertDialog.Builder(a).setTitle("Отвязать телефон?")
                .setMessage("Отправка на felgon.ru остановится, очередь будет удалена. "
                        + "Проверки на телефоне продолжатся по вашему расписанию. "
                        + "Журнал и уже отправленные данные сохранятся.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Отвязать", (d, id) -> Sync.unpair(a, error -> {
                    if (a.isFinishing() || a.isDestroyed()) return;
                    refresh();
                    toast(TextUtils.isEmpty(error) ? "Отправка остановлена" : error);
                })).show();
    }

    private void consent(String linkedCode) {
        boolean prefilled = !TextUtils.isEmpty(linkedCode);
        ScrollView scroll = new ScrollView(a);
        LinearLayout form = a.group(false);
        a.pad(form, 22, 10);
        scroll.addView(form, MATCH, WRAP);
        a.text(form, prefilled ? "Сверьте код с тем, кто подключает телефон к felgon.ru."
                : "Введите одноразовый код с felgon.ru/monitor/ или отсканируйте QR-код камерой телефона.",
                15, INK, false, 0);
        EditText code = a.line(form, new EditText(a), 10);
        code.setSingleLine(true);
        code.setHint("Код из 12 знаков");
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        code.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        code.setSaveEnabled(false);
        if (prefilled) code.setText(linkedCode);
        else if (linkedCode != null) code.setError("Проверьте ссылку или введите код вручную");
        a.text(form, "На felgon.ru будут доступны список сайтов, ваше расписание, новые результаты и снимки страниц, если они включены. "
                + "Старые записи журнала не отправляются.", 14, INK, false, 10);
        a.text(form, "Проверки идут через SIM. Для отправки также используется Wi‑Fi. " + SETTINGS,
                14, MUTED, false, 9);
        CheckBox agree = a.line(form, new CheckBox(a), 10);
        agree.setText("Разрешаю передачу этих данных");
        agree.setTextSize(15);
        agree.setTextColor(INK);
        agree.setMinHeight(a.dp(48));
        agree.setFilterTouchesWhenObscured(true);
        AlertDialog dialog = new AlertDialog.Builder(a).setTitle("Подключить телефон?")
                .setView(scroll).setNegativeButton("Отмена", null)
                .setPositiveButton("Подключить", null).create();
        popup = dialog;
        dialog.setOnDismissListener(ignored -> {
            code.getText().clear();
            if (popup == dialog) popup = null;
        });
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        dialog.setOnShowListener(unused -> {
            Button submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            submit.setFilterTouchesWhenObscured(true);
            submit.setEnabled(false);
            agree.setOnCheckedChangeListener((btn, checked) -> submit.setEnabled(checked && !pairing));
            submit.setOnClickListener(v -> {
                if (!agree.isChecked() || pairing) return;
                String raw = code.getText().toString().trim().replace(" ", "").replace("-", "");
                if (!raw.matches("[A-Za-z0-9]{12}")) {
                    code.requestFocus();
                    code.setError("Нужно 12 латинских букв или цифр");
                    return;
                }
                Sync.State current = Sync.state(a);
                if (current.disconnecting || (current.paired && !current.reauth)) {
                    open(null);
                    return;
                }
                pairing = true;
                busy(dialog, code, agree, true);
                Sync.pair(a, raw.toUpperCase(Locale.ROOT), error -> {
                    pairing = false;
                    if (a.isFinishing() || a.isDestroyed()) return;
                    refresh();
                    if (TextUtils.isEmpty(error)) {
                        dialog.dismiss();
                        toast("Телефон подключён к felgon.ru");
                    } else if (dialog.isShowing()) {
                        busy(dialog, code, agree, false);
                        code.requestFocus();
                        code.setError(error);
                    }
                });
            });
        });
        dialog.show();
    }

    private static void busy(AlertDialog dialog, EditText code, CheckBox agree, boolean busy) {
        dialog.setCancelable(!busy);
        code.setEnabled(!busy);
        agree.setEnabled(!busy);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!busy);
        Button submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        submit.setText(busy ? "Подключаем…" : "Подключить");
        submit.setEnabled(!busy);
    }

    private void toast(String message) { Toast.makeText(a, message, Toast.LENGTH_LONG).show(); }
}
