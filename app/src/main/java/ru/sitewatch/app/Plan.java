package ru.sitewatch.app;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class Plan {
    static final String[] SHORT = {"Пн","Вт","Ср","Чт","Пт","Сб","Вс"};
    static final String[] FULL = {"Понедельник","Вторник","Среда","Четверг","Пятница","Суббота","Воскресенье"};
    final int[] minutes = {600,600,600,600,600,600,600};
    int days = (1 << 1) | (1 << 4);
    boolean enabled = false;
    boolean shots = true;

    boolean selected(int day) { return (days & (1 << day)) != 0; }

    /** One wall-clock occurrence per selected weekday. A DST overlap uses the earlier offset. */
    long next(long after, ZoneId zone) {
        LocalDate today = Instant.ofEpochMilli(after).atZone(zone).toLocalDate();
        for (int i = 0; i <= 7; i++) {
            LocalDate date = today.plusDays(i);
            int day = date.getDayOfWeek().getValue() - 1;
            if (!selected(day)) continue;
            int m = minutes[day];
            long instant = date.atTime(m / 60, m % 60).atZone(zone).toInstant().toEpochMilli();
            if (instant > after) return instant;
        }
        throw new IllegalStateException("Выберите хотя бы один день");
    }

    static String time(int minute) {
        return String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
    }

    String summary() {
        Map<Integer,ArrayList<String>> groups = new LinkedHashMap<>();
        for (int i = 0; i < 7; i++) {
            if (selected(i)) groups.computeIfAbsent(minutes[i], k -> new ArrayList<>()).add(SHORT[i]);
        }
        ArrayList<String> pieces = new ArrayList<>();
        for (Map.Entry<Integer,ArrayList<String>> group : groups.entrySet()) {
            String days = group.getValue().size() == 7 ? "Ежедневно" : String.join(", ", group.getValue());
            pieces.add(days + " в " + time(group.getKey()));
        }
        return String.join("  ·  ", pieces);
    }
}
