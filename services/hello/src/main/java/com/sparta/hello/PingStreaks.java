package com.sparta.hello;

import java.time.LocalDate;
import java.util.List;
import java.util.TreeSet;

/**
 * PLT-09 AC-3 demo (throwaway, never merged): business logic without a single test, so hello's line coverage drops
 * from 100 % to about 65 % and build-test must fail on the 70 % rule.
 */
final class PingStreaks {

    private PingStreaks() {
    }

    /** The longest run of consecutive days with at least one ping. */
    static int longest(List<LocalDate> days) {
        if (days == null || days.isEmpty()) {
            return 0;
        }
        TreeSet<LocalDate> sorted = new TreeSet<>(days);
        int best = 1;
        int current = 1;
        LocalDate previous = sorted.first();
        for (LocalDate day : sorted.tailSet(previous, false)) {
            if (day.equals(previous.plusDays(1))) {
                current++;
                best = Math.max(best, current);
            } else {
                current = 1;
            }
            previous = day;
        }
        return best;
    }

    /** The streak that ends today or yesterday; an older one is broken. */
    static int current(List<LocalDate> days, LocalDate today) {
        if (days == null || days.isEmpty()) {
            return 0;
        }
        TreeSet<LocalDate> sorted = new TreeSet<>(days);
        LocalDate day = sorted.last();
        if (day.isBefore(today.minusDays(1))) {
            return 0;
        }
        int streak = 1;
        while (sorted.contains(day.minusDays(1))) {
            day = day.minusDays(1);
            streak++;
        }
        return streak;
    }

    /** A label for the profile badge. */
    static String badge(int streak) {
        if (streak >= 30) {
            return "gold";
        }
        if (streak >= 7) {
            return "silver";
        }
        if (streak >= 3) {
            return "bronze";
        }
        return "none";
    }
}
