package ru.sitewatch.app;

import java.time.ZoneId;
import java.time.ZonedDateTime;

public final class PlanTest {
    private static void test(Plan plan, String zone, String start, String expected) {
        long actual = plan.next(ZonedDateTime.parse(start).toInstant().toEpochMilli(), ZoneId.of(zone));
        if (actual != ZonedDateTime.parse(expected).toInstant().toEpochMilli()) throw new AssertionError(start);
    }
    public static void main(String[] args) {
        String moscow = "Europe/Moscow";
        Plan plan = new Plan();
        test(plan, moscow, "2026-12-15T09:59:59+03:00", "2026-12-15T10:00+03:00");
        test(plan, moscow, "2026-12-15T10:00+03:00", "2026-12-18T10:00+03:00");
        test(plan, moscow, "2026-12-19T13:00+03:00", "2026-12-22T10:00+03:00");
        if (!plan.summary().equals("Вт, Пт в 10:00")) throw new AssertionError();
        plan.days = 1 << 3;
        plan.minutes[3] = 22*60+17;
        test(plan, moscow, "2026-12-31T12:05+03:00", "2026-12-31T22:17+03:00");
        test(plan, moscow, "2026-12-31T22:18+03:00", "2027-01-07T22:17+03:00");
        plan.days = 1 << 6;
        plan.minutes[6] = 150;
        test(plan, "Europe/Berlin", "2026-03-29T01:55+01:00", "2026-03-29T03:30+02:00");
        test(plan, "Europe/Berlin", "2026-10-25T02:45+02:00", "2026-11-01T02:30+01:00");
        plan.days = 0;
        try {
            plan.next(0, ZoneId.of(moscow));
            throw new AssertionError();
        } catch (IllegalStateException expected) { }
        System.out.println("PlanTest OK");
    }
}
