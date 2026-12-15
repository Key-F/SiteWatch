package ru.sitewatch.app;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/** One notification per run. Only the HTTP result affects availability. */
final class CheckSummary {
    static final String NO_NETWORK = "Мобильная сеть недоступна";
    static final String LOST = "Мобильное соединение прервано";
    private static final int MAX_ERRORS = 5;
    private final List<String> problems = new ArrayList<>();
    private int total, available, skipped;
    private boolean interrupted;
    private String firstHost;

    void add(String url, boolean ok, int code, String description) {
        total++;
        if (!ok && code == 0 && NO_NETWORK.equals(description)) skipped++;
        if (ok) {
            available++;
        } else if (problems.size() < MAX_ERRORS) {
            String host = hostOnly(url);
            if (problems.isEmpty()) firstHost = host;
            String reason = reason(code, description);
            problems.add(host == null ? reason : host + " — " + reason);
        }
    }

    void incomplete() { interrupted = true; }
    int count() { return total; }
    boolean allOk() { return !interrupted && total > 0 && available == total; }

    String title() {
        if (!interrupted && total > 0 && skipped == total) return NO_NETWORK;
        if (interrupted || total == 0) return "Проверка не завершена";
        return allOk() ? "Проверка завершена · Всё в порядке" : "Проверка завершена · Есть ошибки";
    }

    String body() {
        if (interrupted) return "Внутренняя ошибка. Повторите проверку.";
        if (total == 0) return "Нет сайтов для проверки.";
        if (skipped == total) return "Сайты не проверены. Проверьте мобильные данные.";
        return stats() + (firstHost == null ? "" : " · " + firstHost);
    }

    String expanded() {
        if (total == 0 || allOk() || (!interrupted && skipped == total)) return body();
        StringBuilder text = new StringBuilder();
        if (interrupted) text.append(body()).append("\nПроверено сайтов — ").append(total);
        else text.append(stats());
        for (String problem : problems) text.append('\n').append(problem);
        int more = total - available - problems.size();
        if (more > 0) text.append("\nОстальные ошибки в журнале — ").append(more);
        return text.toString();
    }

    private String stats() { return "Доступно " + available + " из " + total; }

    private static String hostOnly(String url) {
        if (url == null) return null;
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return null;
            String host = uri.getHost();
            return host != null && host.length() <= 80 ? host : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    // A raw exception or a server message can contain credentials or a private URL.
    // Only the known local diagnostics from Probe may reach the lock screen.
    private static String reason(int code, String description) {
        boolean hasCode = code >= 100 && code <= 599;
        String http = "HTTP " + code;
        String prefix = http + " · ";
        String detail = description == null ? "" : description;
        if (detail.startsWith(prefix)) detail = detail.substring(prefix.length());
        switch (detail) {
            case NO_NETWORK:
            case LOST:
            case "Слишком много перенаправлений":
            case "Сервер не указал адрес перенаправления":
            case "Переход с HTTPS на HTTP заблокирован":
            case "Цикл перенаправлений":
            case "Ответ сервера не распознан":
            case "Превышено время ожидания ответа":
            case "Не удалось определить IP-адрес сайта":
            case "Не удалось установить защищённое соединение":
            case "Не удалось подключиться к серверу":
            case "Некорректный адрес сайта":
            case "Некорректный адрес перенаправления":
            case "Система запретила подключение":
            case "Ошибка соединения":
            case "Android запретил прямое соединение. Проверьте VPN и ограничения сети":
            case "Нет маршрута до сервера по мобильной сети":
            case "Соединение сброшено до получения ответа":
            case "Не удалось направить запрос через мобильную сеть":
            case "Android запретил соединение по HTTP":
            case "Ответ получен не полностью":
                return hasCode ? prefix + detail : detail;
            default:
                if (!hasCode) return "Нет подтверждения доступности";
                return code >= 400 ? http : http + " · Ответ не удалось проверить";
        }
    }
}
