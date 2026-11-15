package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.received.ReceivedItem;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;

/** Plans fixed 2.3.35 receipt numbers without allocating or writing target records. */
public final class V2ReceiptNumbering {
    private static final Pattern SOURCE_NUMBER = Pattern.compile("R([0-9]+)-([0-9]{8})");

    private V2ReceiptNumbering() { }

    public static Plan plan(List<String> sourceNames, Long sourceCounter) {
        if (sourceNames == null) {
            throw new IllegalArgumentException("2.3.35 received item names are required");
        }
        var entries = new ArrayList<Entry>();
        var problems = new ArrayList<Problem>();
        var names = new HashMap<String, Integer>();
        var sequences = new HashMap<Long, Integer>();
        for (int index = 0; index < sourceNames.size(); index++) {
            int position = index + 1;
            String name = sourceNames.get(index);
            var matcher = name == null ? null : SOURCE_NUMBER.matcher(name);
            if (matcher == null || !matcher.matches()) {
                problems.add(new Problem(Code.INVALID_NAME, position, null));
                continue;
            }
            Integer sameName = names.putIfAbsent(name, position);
            if (sameName != null) {
                problems.add(new Problem(Code.DUPLICATE_NAME, position, sameName));
                continue;
            }
            long sequence;
            try {
                sequence = Long.parseLong(matcher.group(1));
                if (sequence < 1) { throw new NumberFormatException(); }
            } catch (NumberFormatException error) {
                problems.add(new Problem(Code.INVALID_SEQUENCE, position, null));
                continue;
            }
            try {
                var date = LocalDate.parse(matcher.group(2), DateTimeFormatter.BASIC_ISO_DATE);
                if (date.getYear() < 1) { throw new DateTimeParseException("Invalid year", "", 0); }
            } catch (DateTimeParseException error) {
                problems.add(new Problem(Code.INVALID_DATE, position, null));
                continue;
            }
            Integer sameSequence = sequences.putIfAbsent(sequence, position);
            if (sameSequence != null) {
                problems.add(new Problem(Code.DUPLICATE_SEQUENCE, position, sameSequence));
                continue;
            }
            entries.add(new Entry(name, sequence, ReceivedItem.number(sequence)));
        }
        if (sourceCounter != null && sourceCounter < 0) {
            problems.add(new Problem(Code.INVALID_COUNTER, null, null));
        }
        if (!problems.isEmpty()) { throw new InvalidNumbering(problems); }

        entries.sort(Comparator.comparingLong(Entry::sequence));
        long maximum = entries.isEmpty() ? 0 : entries.getLast().sequence();
        long allocatedThrough = Math.max(sourceCounter == null ? 0 : sourceCounter, maximum);
        if (allocatedThrough == Long.MAX_VALUE) {
            throw new InvalidNumbering(List.of(new Problem(Code.SEQUENCE_EXHAUSTED, null, null)));
        }
        return new Plan(List.copyOf(entries), sourceCounter, maximum, allocatedThrough, allocatedThrough + 1);
    }

    public record Entry(String sourceName, long sequence, String number) { }

    public record Plan(List<Entry> entries, Long sourceCounter, long maximumExistingSequence,
                       long allocatedThrough, long nextSequence) {
        /** The current target allocator cannot preserve this source counter using records alone. */
        public boolean requiresHighWatermarkPreservation() {
            return allocatedThrough > maximumExistingSequence;
        }
    }

    public enum Code {
        INVALID_NAME, INVALID_SEQUENCE, INVALID_DATE, DUPLICATE_NAME, DUPLICATE_SEQUENCE,
        INVALID_COUNTER, SEQUENCE_EXHAUSTED
    }

    /** Source positions are one-based; null denotes a counter or whole-plan problem. */
    public record Problem(Code code, Integer sourcePosition, Integer conflictingPosition) { }

    public static final class InvalidNumbering extends IllegalArgumentException {
        private final List<Problem> problems;

        private InvalidNumbering(List<Problem> problems) {
            super("2.3.35 receipt numbering is invalid: " + problems);
            this.problems = List.copyOf(problems);
        }

        public List<Problem> problems() { return problems; }
    }
}
