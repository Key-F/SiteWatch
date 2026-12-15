package ru.sitewatch.app;

public final class CheckSummaryTest {
    private static void expect(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    public static void main(String[] args) {
        CheckSummary ok = new CheckSummary();
        expect(!ok.allOk() && ok.count() == 0, "Empty batch");
        ok.add("https://consultant.ru/", true, 200, "Снимок не получен");
        ok.add("https://login.consultant.ru/", true, 204, "");
        expect(ok.count() == 2 && ok.allOk(), "Two successful HTTP responses");
        expect("Проверка завершена · Всё в порядке".equals(ok.title()), "Success title");
        expect("Доступно 2 из 2".equals(ok.body()) && ok.body().equals(ok.expanded()), "Success body");

        CheckSummary failed = new CheckSummary();
        failed.add("https://consultant.ru/", true, 200, "");
        failed.add("https://secret:password@login.consultant.ru:8443/path?token=key#part",
                false, 503, "unexpected response containing secret");
        expect(!failed.allOk() && failed.count() == 2, "Mixed results");
        expect("Проверка завершена · Есть ошибки".equals(failed.title()), "Failure title");
        expect("Доступно 1 из 2 · login.consultant.ru".equals(failed.body()), "Host only");
        expect("Доступно 1 из 2\nlogin.consultant.ru — HTTP 503".equals(failed.expanded()), "Redaction");
        failed.add("https://example.org/", false, 200, "HTTP 200 · Ответ получен не полностью");
        failed.add("https://example.com/", false, 0, "Превышено время ожидания ответа");
        failed.add("secret malformed url", false, 0, "secret");
        failed.add(null, false, 0, null);
        failed.add("https://sixth.org/", false, 404, "");
        expect(failed.expanded().contains("HTTP 200 · Ответ получен не полностью"), "Incomplete body");
        expect(failed.expanded().contains("Превышено время ожидания ответа"), "Network issue");
        expect(!failed.expanded().contains("secret"), "Malformed inputs stay private");
        expect(!failed.expanded().contains("sixth.org") && failed.expanded().endsWith("— 1"), "List limit");

        CheckSummary offline = new CheckSummary();
        offline.add("https://example.com/", false, 0, CheckSummary.NO_NETWORK);
        offline.add("https://example.org/", false, 0, CheckSummary.NO_NETWORK);
        expect(!offline.allOk() && offline.title().equals(CheckSummary.NO_NETWORK), "No SIM");
        expect(offline.expanded().contains("не проверены") && !offline.body().contains("0 из"), "Skip offline");
        offline.add("https://example.net/", false, 0, CheckSummary.LOST);
        expect(offline.expanded().contains(CheckSummary.LOST), "Dropped mobile data");

        ok.incomplete();
        expect(!ok.allOk() && "Проверка не завершена".equals(ok.title()), "Interrupted batch");
        expect(ok.body().contains("ошибка") && ok.expanded().contains("Проверено сайтов — 2"), "Reason");
        System.out.println("CheckSummaryTest OK");
    }
}
