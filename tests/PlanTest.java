package ru.sitewatch.app;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;

public final class PlanTest {
    private static void expect(boolean expression, String reason) {
        if (!expression) throw new AssertionError(reason);
    }

    private static void test(Plan plan, String zone, String start, String expected) {
        long actual = plan.next(ZonedDateTime.parse(start).toInstant().toEpochMilli(), ZoneId.of(zone));
        if (actual != ZonedDateTime.parse(expected).toInstant().toEpochMilli()) throw new AssertionError(start);
    }
    private static void editing() {
        Plan plan = new Plan();
        int initialDays = plan.days;
        int monday = 0;
        expect(!plan.removeTime(monday, 600), "keep the last time");
        expect(plan.addTime(monday, 1439) && plan.addTime(monday, 0), "both day boundaries");
        expect(!plan.addTime(monday, -1) && !plan.addTime(monday, 1440), "invalid time");
        expect(!plan.addTime(monday, 600), "duplicate add");
        expect(plan.changeTime(monday, 600, 600), "unchanged");
        expect(!plan.changeTime(monday, 600, 0), "duplicate change");
        expect(!plan.changeTime(monday, 600, -1), "invalid change");
        expect(!plan.changeTime(monday, 500, 301), "missing old time");
        expect(Arrays.equals(plan.times(monday), new int[]{0, 600, 1439}), "sorted, no lost values");
        expect(plan.changeTime(monday, 1439, 59), "move before another time");
        expect(plan.encode(monday).equals("0,59,600"), "sorted encoding");
        plan.times(monday)[0] = 77;
        expect(plan.times(monday)[0] == 0, "immutable snapshot");
        expect(plan.removeTime(monday, 59) && !plan.removeTime(monday, 59), "delete only once");
        expect(plan.days == initialDays && !plan.selected(monday), "edits must not enable a day");
        expect(plan.summary().equals("Вт, Пт в 10:00"), "hidden times on disabled days");
        plan.days = 1 << monday;
        test(plan, "UTC", "2026-12-20T23:59Z", "2026-12-21T00:00Z");
    }

    private static void storage() {
        Plan plan = new Plan();
        plan.restore(0, null, 827);
        plan.restore(1, "bad, 600,1439,0,600,,1440,-1,99999999999", 300);
        plan.restore(2, "garbage,-2,1560", 0);
        plan.restore(3, "", -1);
        expect(plan.encode(0).equals("827"), "migration");
        expect(plan.encode(1).equals("0,600,1439"), "drop malformed and duplicate values");
        expect(plan.encode(2).equals("0") && plan.encode(3).equals("600"), "fallback");
        Plan restored = new Plan();
        for (int day = 0; day < 7; day++) {
            restored.restore(day, plan.encode(day), 222);
            expect(Arrays.equals(plan.times(day), restored.times(day)), "roundtrip");
        }
        expect(restored.days == plan.days, "restore must preserve selected days");
    }

    private static void summary() {
        Plan plan = new Plan();
        plan.addTime(1, 1080);
        expect(plan.summary().equals("Вт в 10:00 и 18:00  ·  Пт в 10:00"), "separate weekdays");
        plan.restore(4, "1080,600", 900);
        expect(plan.summary().equals("Вт, Пт в 10:00 и 18:00"), "group equivalent time sets");
        plan.days = 127;
        for (int d = 0; d < 7; d++) plan.restore(d, "0,60,120,180", 0);
        expect(plan.summary().equals("Ежедневно — 4 раза в день"), "compact daily schedule");
        for (int d = 0; d < 7; d++) plan.addTime(d, 600 + d);
        expect(plan.summary().equals("Ежедневно  ·  35 проверок в неделю"), "compact week");
    }

    private static void scheduling() {
        String moscow = "Europe/Moscow";
        Plan plan = new Plan();
        test(plan, moscow, "2026-12-15T09:59:59+03:00", "2026-12-15T10:00+03:00");
        test(plan, moscow, "2026-12-15T10:00+03:00", "2026-12-18T10:00+03:00");
        test(plan, moscow, "2026-12-19T13:00+03:00", "2026-12-22T10:00+03:00");
        expect(plan.summary().equals("Вт, Пт в 10:00"), "default");
        plan.addTime(1, 1080);
        plan.addTime(1, 605);
        test(plan, moscow, "2026-12-15T10:00+03:00", "2026-12-15T10:05+03:00");
        test(plan, moscow, "2026-12-15T10:05+03:00", "2026-12-15T18:00+03:00");
        test(plan, moscow, "2026-12-15T18:00+03:00", "2026-12-18T10:00+03:00");
        test(plan, "UTC", "2026-12-15T10:05+03:00", "2026-12-15T10:00Z");
        plan.days = 1 << 1;
        test(plan, moscow, "2026-12-15T18:00+03:00", "2026-12-22T10:00+03:00");
        plan.days = 1 << 3;
        plan.changeTime(3, 600, 22*60+17);
        test(plan, moscow, "2026-12-31T12:05+03:00", "2026-12-31T22:17+03:00");
        test(plan, moscow, "2026-12-31T22:18+03:00", "2027-01-07T22:17+03:00");
        plan.days = 1 << 6;
        plan.changeTime(6, 600, 150);
        test(plan, "Europe/Berlin", "2026-03-29T01:55+01:00", "2026-03-29T03:30+02:00");
        test(plan, "Europe/Berlin", "2026-10-25T02:45+02:00", "2026-11-01T02:30+01:00");
        plan.addTime(6, 190);
        plan.addTime(6, 210);
        test(plan, "Europe/Berlin", "2026-03-29T01:55+01:00", "2026-03-29T03:10+02:00");
        test(plan, "Europe/Berlin", "2026-03-29T03:10+02:00", "2026-03-29T03:30+02:00");
        test(plan, "Europe/Berlin", "2026-03-29T03:30+02:00", "2026-04-05T02:30+02:00");
        test(plan, "Europe/Berlin", "2026-10-25T02:00+01:00", "2026-10-25T03:10+01:00");
        plan.days = 0;
        try {
            plan.next(0, ZoneId.of(moscow));
            throw new AssertionError();
        } catch (IllegalStateException expected) { }
    }

    public static void main(String[] args) {
        editing();
        storage();
        summary();
        scheduling();
        System.out.println("PlanTest OK");
    }
}
