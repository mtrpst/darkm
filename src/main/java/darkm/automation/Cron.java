package darkm.automation;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/** Five-field cron, evaluated as UTC instants in the configured time zone. */
final class Cron {
    private static final String[] MONTHS = {"january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december"};
    private static final String[] DAYS = {"sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"};
    private final Field minute, hour, day, month, weekday;
    private final ZoneId zone;

    Cron(String expression, String timezone) {
        String[] parts = expression.trim().split("\\s+");
        if (parts.length != 5 || expression.contains("\n") || expression.contains("\r"))
            throw new IllegalArgumentException("Schedule must contain five cron fields");
        try { zone = ZoneId.of(timezone); }
        catch (Exception e) { throw new IllegalArgumentException("Invalid schedule timezone: " + timezone); }
        minute = new Field(parts[0], 0, 59, null, false);
        hour = new Field(parts[1], 0, 23, null, false);
        day = new Field(parts[2], 1, 31, null, false);
        month = new Field(parts[3], 1, 12, MONTHS, false);
        weekday = new Field(parts[4], 0, 7, DAYS, true);
    }

    Instant next(Instant after) {
        Instant next = after.truncatedTo(ChronoUnit.MINUTES).plus(1, ChronoUnit.MINUTES);
        for (int i = 0; i < 8 * 366 * 24 * 60; i++, next = next.plus(1, ChronoUnit.MINUTES)) {
            ZonedDateTime local = next.atZone(zone);
            boolean dm = day.has(local.getDayOfMonth());
            boolean dw = weekday.has(local.getDayOfWeek().getValue() % 7);
            if (minute.has(local.getMinute()) && hour.has(local.getHour()) && month.has(local.getMonthValue())
                    && (day.star || weekday.star ? dm && dw : dm || dw)) return next;
        }
        throw new IllegalArgumentException("Schedule has no possible occurrence");
    }

    private static final class Field {
        private final boolean[] values;
        private final boolean star;

        Field(String input, int min, int max, String[] names, boolean sunday) {
            values = new boolean[max + 1];
            star = input.startsWith("*");
            try {
                for (String item : input.split(",", -1)) {
                    String[] stepParts = item.split("/", -1);
                    if (stepParts.length > 2 || stepParts[0].isEmpty()) throw new IllegalArgumentException();
                    int step = stepParts.length == 2 ? Integer.parseInt(stepParts[1]) : 1;
                    if (step <= 0) throw new IllegalArgumentException();
                    String[] range = stepParts[0].split("-", -1);
                    if (range.length > 2) throw new IllegalArgumentException();
                    int start = range[0].equals("*") ? min : value(range[0], names, min);
                    int end = range[0].equals("*") ? max : range.length == 2 ? value(range[1], names, min) : stepParts.length == 2 ? max : start;
                    if (start < min || end > max || start > end) throw new IllegalArgumentException();
                    for (int n = start; n <= end; ) {
                        values[sunday && n == 7 ? 0 : n] = true;
                        if (step > end - n) break;
                        n += step;
                    }
                }
            } catch (RuntimeException e) { throw new IllegalArgumentException("Invalid cron field: " + input); }
        }

        private static int value(String value, String[] names, int start) {
            if (names != null) {
                String lower = value.toLowerCase(Locale.ROOT);
                for (int i = 0; i < names.length; i++)
                    if (lower.equals(names[i]) || lower.equals(names[i].substring(0, 3))) return i + start;
            }
            return Integer.parseInt(value);
        }

        boolean has(int value) { return value >= 0 && value < values.length && values[value]; }
    }
}
