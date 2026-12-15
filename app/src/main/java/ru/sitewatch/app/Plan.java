package ru.sitewatch.app;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

final class Plan {
    static final String[] SHORT = {"Пн","Вт","Ср","Чт","Пт","Сб","Вс"};
    static final String[] FULL = {"Понедельник","Вторник","Среда","Четверг","Пятница","Суббота","Воскресенье"};
    private static final int DEFAULT_TIME = 10 * 60;
    private final ArrayList<TreeSet<Integer>> slots = new ArrayList<>(7);
    int days = (1 << 1) | (1 << 4);
    boolean enabled = false;
    boolean shots = true;

    Plan() {
        for (int day = 0; day < 7; day++) {
            TreeSet<Integer> times = new TreeSet<>();
            times.add(DEFAULT_TIME);
            slots.add(times);
        }
    }

    boolean selected(int day) { return (days & (1 << day)) != 0; }

    private static boolean valid(int value) { return value >= 0 && value < 24 * 60; }

    int[] times(int day) {
        TreeSet<Integer> times = slots.get(day);
        int[] result = new int[times.size()];
        int index = 0;
        for (int minute : times) result[index++] = minute;
        return result;
    }

    boolean addTime(int day, int value) {
        return valid(value) && slots.get(day).add(value);
    }

    boolean changeTime(int day, int oldValue, int newValue) {
        TreeSet<Integer> times = slots.get(day);
        if (!valid(newValue) || !times.contains(oldValue)) return false;
        if (oldValue == newValue) return true;
        if (!times.add(newValue)) return false;
        times.remove(oldValue);
        return true;
    }

    boolean removeTime(int day, int value) {
        TreeSet<Integer> times = slots.get(day);
        return times.size() > 1 && times.remove(value);
    }

    String encode(int day) {
        StringBuilder result = new StringBuilder();
        for (int minute : slots.get(day)) {
            if (result.length() != 0) result.append(',');
            result.append(minute);
        }
        return result.toString();
    }

    void restore(int day, String encoded, int legacyMinute) {
        TreeSet<Integer> times = slots.get(day);
        times.clear();
        if (encoded != null) {
            for (String token : encoded.split(",")) {
                try { addTime(day, Integer.parseInt(token.trim())); }
                catch (NumberFormatException ignored) { }
            }
        }
        if (times.isEmpty()) times.add(valid(legacyMinute) ? legacyMinute : DEFAULT_TIME);
    }

    /** Strictly after the given instant. A DST overlap uses only the earlier offset. */
    long next(long after, ZoneId zone) {
        LocalDate today = Instant.ofEpochMilli(after).atZone(zone).toLocalDate();
        long best = Long.MAX_VALUE;
        for (int i = 0; i <= 7; i++) {
            LocalDate date = today.plusDays(i);
            int day = date.getDayOfWeek().getValue() - 1;
            if (!selected(day)) continue;
            // A spring gap can move 02:50 past 03:10. Compare actual instants.
            for (int m : slots.get(day)) {
                long instant = date.atTime(m / 60, m % 60).atZone(zone).toInstant().toEpochMilli();
                if (instant > after && instant < best) best = instant;
            }
            if (best != Long.MAX_VALUE && best < date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
                return best;
        }
        if (best != Long.MAX_VALUE) return best;
        throw new IllegalStateException("Выберите хотя бы один день");
    }

    static String time(int minute) {
        return String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
    }

    private static String dayLabel(ArrayList<String> days) {
        return days.size() == 7 ? "Ежедневно" : String.join(", ", days);
    }

    private static String plural(int n, String one, String few, String many) {
        if (n % 100 >= 11 && n % 100 <= 14) return many;
        if (n % 10 == 1) return one;
        return n % 10 >= 2 && n % 10 <= 4 ? few : many;
    }

    private static String timeLabel(TreeSet<Integer> times) {
        int n = times.size();
        if (n > 3) return " — " + n + plural(n, " раз", " раза", " раз") + " в день";
        StringBuilder result = new StringBuilder(" в ");
        int index = 0;
        for (int minute : times) {
            if (index > 0) result.append(index == n - 1 ? " и " : ", ");
            result.append(time(minute));
            index++;
        }
        return result.toString();
    }

    String summary() {
        Map<TreeSet<Integer>,ArrayList<String>> groups = new LinkedHashMap<>();
        ArrayList<String> selectedDays = new ArrayList<>();
        int count = 0;
        for (int i = 0; i < 7; i++) {
            if (!selected(i)) continue;
            selectedDays.add(SHORT[i]);
            count += slots.get(i).size();
            groups.computeIfAbsent(slots.get(i), k -> new ArrayList<>()).add(SHORT[i]);
        }
        ArrayList<String> pieces = new ArrayList<>();
        for (Map.Entry<TreeSet<Integer>,ArrayList<String>> group : groups.entrySet()) {
            pieces.add(dayLabel(group.getValue()) + timeLabel(group.getKey()));
        }
        String detail = String.join("  ·  ", pieces);
        if (detail.length() <= 64) return detail;
        return dayLabel(selectedDays) + "  ·  " + count
                + plural(count, " проверка", " проверки", " проверок") + " в неделю";
    }
}
