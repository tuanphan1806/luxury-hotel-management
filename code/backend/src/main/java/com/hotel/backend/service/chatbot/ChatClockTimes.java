package com.hotel.backend.service.chatbot;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Clock readings in hotel-local time. Durations (e.g. "ở thêm 2 giờ") are not arrival times. */
public record ChatClockTimes(List<Reading> readings, boolean invalid) {
    public enum Field { ARRIVAL, DEPARTURE, UNSPECIFIED }
    public record Reading(int start, int end, LocalTime time, Field field) {}

    private static final Pattern CLOCK = Pattern.compile(
            "(?<![\\p{L}\\d/:])(?<!\\d{4}-)(?<!\\d{2}-\\d{2}-)(\\d{1,3})"
            + "(?:(?:\\s*(h|gio|:)\\s*(?:(\\d{1,3}|ruoi)(?![/-]\\d)(?:\\s*phut)?)?\\s*(am|pm|sang|trua|chieu|toi|dem)?)"
            + "|\\s*(am|pm|sang|trua|chieu|toi|dem))\\b");
    private static final Pattern FIELD = Pattern.compile(
            "\\b(?:(nhan|check[ -]?in|arrive|arrival|gio vao|den luc|vao luc)|tra|check[ -]?out|leave|depart|departure|gio ra)\\b");
    private static final Pattern ALTERNATIVE = Pattern.compile("\\b(hoac|hay la|chu khong|thay vi|or|instead of|rather than)\\b");
    private static final Pattern EVENING_PREFIX = Pattern.compile("\\b(?:toi|chieu) (?:nay|mai)(?: luc)?\\s*$");
    private static final Pattern DURATION_PREFIX = Pattern.compile(
            "\\b(?:nghi|thue|o|them|som|muon|trong|keo dai|cho|goi|for|stay|extra|another)\\s*$");
    private static final Pattern CLOCK_PREFIX = Pattern.compile(
            "\\b(?:tu|vao|luc|den|nhan|tra|ra|phong|in|out|from|at|to|thanh|sang)\\s*$");
    private static final Pattern EXTENSION = Pattern.compile(
            "\\b(?:o them|tra muon|tra phong muon|gia han(?: them)?|keo dai(?: them)?|stay (?:another|an extra)|extend by)\\s+"
                    + "(\\d{1,2}|mot|hai|ba|one|two|three)\\s*(gio|tieng|h|hours?)\\b");
    private static final Pattern NEXT_DAY = Pattern.compile("\\b(hom sau|ngay sau|sang mai|next day|next morning)\\b");
    private static final Pattern SAME_DAY = Pattern.compile("\\b(cung ngay|trong ngay|same day)\\b");

    public static ChatClockTimes read(String text) {
        var matcher = CLOCK.matcher(text);
        var readings = new ArrayList<Reading>();
        while (matcher.find()) {
            int hour = Integer.parseInt(matcher.group(1));
            String unit = matcher.group(2);
            String minutes = matcher.group(3);
            String period = matcher.group(4) == null ? matcher.group(5) : matcher.group(4);
            String prefix = text.substring(0, matcher.start());
            if (period == null && minutes == null && !":".equals(unit)
                    && (DURATION_PREFIX.matcher(prefix).find()
                        || ("gio".equals(unit) || hour == 24) && !CLOCK_PREFIX.matcher(prefix).find())) {
                continue;
            }
            int minute = minutes == null ? 0 : "ruoi".equals(minutes) ? 30 : Integer.parseInt(minutes);
            if (period == null && EVENING_PREFIX.matcher(prefix).find()) period = "toi";
            if (hour > 23 || minute > 59 || ":".equals(unit) && minutes == null) {
                return new ChatClockTimes(List.of(), true);
            }
            if (period != null) {
                if (("am".equals(period) || "pm".equals(period)) && (hour < 1 || hour > 12)
                        || "sang".equals(period) && hour > 12
                        || "trua".equals(period) && (hour == 0 || hour > 14)
                        || "chieu".equals(period) && hour == 0) {
                    return new ChatClockTimes(List.of(), true);
                }
                hour = switch (period) {
                    case "am", "sang" -> hour == 12 ? 0 : hour;
                    case "dem" -> hour == 12 ? 0 : hour >= 6 && hour < 12 ? hour + 12 : hour;
                    case "trua" -> hour <= 3 ? hour + 12 : hour;
                    default -> hour < 12 ? hour + 12 : hour;
                };
            }
            int previous = readings.isEmpty() ? 0 : readings.get(readings.size() - 1).end();
            String gap = text.substring(previous, matcher.start());
            var labels = FIELD.matcher(gap);
            Field field = Field.UNSPECIFIED;
            while (labels.find()) {
                field = labels.group(1) == null ? Field.DEPARTURE : Field.ARRIVAL;
            }
            if (!readings.isEmpty() && (ALTERNATIVE.matcher(gap).find()
                    || field != Field.UNSPECIFIED && readings.get(readings.size() - 1).field() == field)) {
                return new ChatClockTimes(List.of(), true);
            }
            readings.add(new Reading(matcher.start(), matcher.end(), LocalTime.of(hour, minute), field));
        }
        return new ChatClockTimes(List.copyOf(readings), false);
    }

    public boolean reversed() {
        return readings.size() == 2 && readings.get(0).field() == Field.DEPARTURE
                && readings.get(1).field() == Field.ARRIVAL;
    }

    public boolean departureOnly() {
        return readings.size() == 1 && readings.get(0).field() == Field.DEPARTURE;
    }

    public List<LocalTime> times() {
        return readings.stream().map(Reading::time).toList();
    }

    public static int extensionHours(String text) {
        var match = EXTENSION.matcher(text);
        if (!match.find()) return 0;
        return switch (match.group(1)) {
            case "mot", "one" -> 1;
            case "hai", "two" -> 2;
            case "ba", "three" -> 3;
            default -> Integer.parseInt(match.group(1));
        };
    }

    public static boolean saysSameDay(String text) {
        return SAME_DAY.matcher(text).find();
    }

    public static boolean rollsOver(String text, LocalTime start, LocalTime end) {
        return !saysSameDay(text) && (end.isBefore(start) || NEXT_DAY.matcher(text).find());
    }
}
