package com.bi1kbu.qsl.migration;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.qso.QsoFields;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.Unstructured;

/** Opt-in, read-only conversion evidence. Neither the private fixture nor values enter reports. */
class V2RealSampleTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void verifiesRealSampleUsingProductionConverters() throws Exception {
        String fixtureSetting = System.getenv("QSL_V2_REAL_FIXTURE");
        assumeTrue(fixtureSetting != null && !fixtureSetting.isBlank(), "Private fixture is not configured");
        String reportSetting = System.getenv("QSL_V2_REAL_REPORT");
        assertTrue(reportSetting != null && !reportSetting.isBlank(), "An explicit private report path is required");
        Path fixturePath = Path.of(fixtureSetting);
        Path reportPath = Path.of(reportSetting);
        assertTrue(fixturePath.isAbsolute() && reportPath.isAbsolute(), "Fixture and report paths must be absolute");
        assertTrue(!fixturePath.normalize().equals(reportPath.normalize()), "The report must not overwrite the fixture");

        JsonNode fixture;
        try (var reader = Files.newBufferedReader(fixturePath, StandardCharsets.UTF_8)) {
            fixture = JSON.readTree(reader);
        }
        String sourceFormat = text(fixture, "/sourceFormat");
        if (sourceFormat == null) { sourceFormat = "CSV"; }
        assertTrue(List.of("CSV", "HALO_NATIVE").contains(sourceFormat), "Unsupported fixture source format");
        boolean nativeSource = sourceFormat.equals("HALO_NATIVE");
        var report = new LinkedHashMap<String, Object>();
        report.put("sourceFormat", sourceFormat);
        report.put("scope", "Offline pure conversion only; no Halo writes or migration execution");
        report.put("rowConvention", nativeSource ? "One-based object position in each native fixture array"
            : "One-based data-row position in each fixture array; CSV header excluded");
        report.put("timeZoneEvidence", "Supplied test zone; not captured from an executing browser");
        report.put("sourceMetadata", nativeSource
            ? "Original Halo metadata retained; source creationTimestamp is checked when present, never synthesized"
            : "CSV-derived metadata.name only; no creationTimestamp is synthesized");
        var qso = new Section();
        var received = new Section();
        var numbering = new Section();
        var eyeball = new Section();
        var applications = new Section();
        var suppression = new Section();
        report.put("qso", qso.data);
        report.put("received", received.data);
        report.put("receiptNumbering", numbering.data);
        report.put("eyeball", eyeball.data);
        report.put("applications", applications.data);
        report.put("nonPhysicalCards", suppression.data);
        report.put("complete", false);
        try {
            var qsoSources = sources(fixture, "qso", nativeSource);
            var receivedSources = sources(fixture, "received", nativeSource);
            var cards = sources(fixture, "cards", nativeSource);
            Map<String, String> activityNames = JSON.convertValue(fixture.required("activities"), new TypeReference<>() { });
            JsonNode counter = fixture.required("receiveCounter");
            assertTrue(counter.isNull() || counter.isIntegralNumber() && counter.canConvertToLong(),
                "Fixture receiveCounter must be an integer or null");
            String suppliedZone = text(fixture, "/browserTimeZone");
            report.put("suppliedTestZone", suppliedZone);
            verifyQsos(qsoSources, qso);
            verifyNumbering(receivedSources, counter.isNull() ? null : counter.longValue(), numbering);
            verifyReceived(receivedSources, activityNames, received);
            verifyEyeball(cards, suppliedZone, nativeSource, eyeball);
            verifySuppression(cards, suppression);
            if (fixture.has("applications")) {
                verifyApplications(cards, sources(fixture, "applications", nativeSource), applications);
            }
            report.put("complete", true);
        } finally {
            // Unexpected exceptions still propagate, while preserving whatever safe evidence exists.
            for (var section : List.of(qso, received, numbering, eyeball, applications, suppression)) { section.finish(); }
            Files.createDirectories(reportPath.toAbsolutePath().getParent());
            Files.writeString(reportPath, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n",
                StandardCharsets.UTF_8);
        }
        int failures = qso.failures.size() + received.failures.size() + numbering.failures.size()
            + eyeball.failures.size() + applications.failures.size() + suppression.failures.size();
        assertTrue(failures == 0, "Conversion or invariant failures: " + failures + "; see the private aggregate report");
    }

    private static void verifyQsos(List<Unstructured> sources, Section report) {
        for (int i = 0; i < sources.size(); i++) {
            int row = i + 1;
            var source = sources.get(i);
            JsonNode before = JSON.valueToTree(source.getData());
            int previous = report.start();
            try {
                var qso = V2QsoConversion.convert(source,
                    new V2QsoConversion.Target("test-qso-" + row, "real-sample", "default", null));
                var fields = qso.getSpec().fields();
                try {
                    QsoInput.validateHistorical(QsoInput.from(fields));
                    report.count("historicalValidation");
                } catch (ResponseStatusException error) {
                    report.fail(row, "TARGET_HISTORICAL_VALIDATION_FAILED", "/spec/fields");
                }
                report.check("test-qso-".concat(Integer.toString(row)).equals(qso.getMetadata().getName())
                    && "real-sample".equals(qso.getSpec().callsignId())
                    && "default".equals(qso.getSpec().activityId()), row, "TARGET_IDENTITY_CHANGED", "/target");
                report.check(fields.stationCallsign() == null, row, "STATION_CALLSIGN_INVENTED", "/spec/fields/stationCallsign");
                verifyCreationFacts(before, qso.getSpec().createdAt(), qso.getSpec().createdBy(),
                    qso.getMetadata().getCreationTimestamp(), row, report);
                verifyQsoTime(before, fields, row, report);
                String notes = fields.details() == null ? null : fields.details().notes();
                verifyOriginalNote(before, notes, row, report);
                for (var mapping : Map.of("myRigPwr", "原我方功率：", "pwr", "原对方功率：").entrySet()) {
                    String raw = text(before, "/spec/" + mapping.getKey());
                    if (raw != null && raw.trim().matches("[HhMmLl]")) {
                        boolean missing = mapping.getKey().equals("myRigPwr") ? fields.txPwr() == null : fields.rxPwr() == null;
                        report.check(missing && notes != null && notes.contains(mapping.getValue() + raw), row,
                            "POWER_LEVEL_NOT_PRESERVED", "/spec/" + mapping.getKey());
                        report.count("powerLevelPreservedAsNote");
                    }
                }
                String operator = text(before, "/spec/operator");
                if (operator != null && !operator.trim().matches("[A-Za-z0-9/]+")) {
                    report.check(fields.details() != null && fields.details().operator() == null
                        && notes != null && notes.contains("原操作员：" + operator), row,
                        "OPERATOR_TEXT_NOT_PRESERVED", "/spec/operator");
                    report.count("operatorTextPreservedAsNote");
                }
                String frequency = text(before, "/spec/freq");
                if (frequency != null && fields.freq() == null && fields.band() == null) {
                    report.check(notes != null && notes.contains("原频率：" + frequency), row,
                        "FREQUENCY_TEXT_NOT_PRESERVED", "/spec/freq");
                    report.count("frequencyTextPreservedAsNote");
                }
                for (var mapping : Map.of("callSign", fields.call() == null, "myRigMode", fields.mode() == null,
                    "freq", fields.freq() == null && fields.band() == null, "myRigPwr", fields.txPwr() == null,
                    "pwr", fields.rxPwr() == null).entrySet()) {
                    if (text(before, "/spec/" + mapping.getKey()) == null) {
                        report.check(mapping.getValue(), row, "MISSING_FIELD_INVENTED", "/spec/" + mapping.getKey());
                        report.count("missingFieldPreserved");
                    }
                }
            } catch (V2QsoConversion.InvalidConversion error) {
                report.fail(row, error.code(), error.path());
            } finally {
                report.check(before.equals(JSON.valueToTree(source.getData())), row, "SOURCE_CHANGED", "/");
            }
            report.end(previous);
        }
    }

    private static void verifyQsoTime(JsonNode source, QsoFields fields, int row, Section report) {
        String rawDate = text(source, "/spec/date");
        String rawTime = text(source, "/spec/time");
        LocalDate date = rawDate == null ? null : LocalDate.parse(rawDate.trim());
        LocalTime time = rawTime == null ? null : parseTime(rawTime);
        String zone = text(source, "/spec/timezone");
        ZoneOffset offset = zone == null ? ZoneOffset.UTC : qsoOffset(zone);
        if (date != null && time != null) {
            // Independent oracle: java.time instant conversion, not the converter's minute arithmetic.
            var utc = date.atTime(time).atOffset(offset).withOffsetSameInstant(ZoneOffset.UTC);
            report.check(utc.toLocalDate().equals(fields.qsoDate())
                && formatTime(utc.toLocalTime(), rawTime).equals(fields.timeOn()), row,
                "UTC_RESULT_MISMATCH", "/spec/date,time,timezone");
            report.count(offset.equals(ZoneOffset.UTC) ? "zeroOffsetChecked" : "nonzeroOffsetChecked");
            if (!date.equals(utc.toLocalDate())) { report.count("utcDateRolloverChecked"); }
        } else {
            LocalTime utc = time == null ? null : time.atOffset(offset).withOffsetSameInstant(ZoneOffset.UTC).toLocalTime();
            report.check(Objects.equals(date, fields.qsoDate())
                && Objects.equals(utc == null ? null : formatTime(utc, rawTime), fields.timeOn()), row,
                "PARTIAL_TIME_NOT_PRESERVED", "/spec/date,time");
            report.count("partialTimeChecked");
        }
    }

    private static ZoneOffset qsoOffset(String original) {
        String zone = original.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", "")
            .replace('＋', '+').replace('－', '-');
        if (List.of("UTC", "GMT", "Z").contains(zone)) { return ZoneOffset.UTC; }
        if (List.of("北京时间", "ASIA/SHANGHAI").contains(zone)) { return ZoneOffset.ofHours(8); }
        String suffix = zone.substring(3);
        if (suffix.matches("[+-]\\d:\\d{2}")) { suffix = suffix.charAt(0) + "0" + suffix.substring(1); }
        return ZoneOffset.of(suffix);
    }

    private static void verifyNumbering(List<Unstructured> sources, Long counter, Section report) {
        var names = sources.stream().map(source -> text(JSON.valueToTree(source.getData()), "/metadata/name")).toList();
        int previous = report.start();
        try {
            var plan = V2ReceiptNumbering.plan(names, counter);
            report.data.put("entries", plan.entries().size());
            report.data.put("maximumExistingSequence", plan.maximumExistingSequence());
            report.data.put("allocatedThrough", plan.allocatedThrough());
            report.data.put("nextSequence", plan.nextSequence());
            long maximum = names.stream().mapToLong(name -> Long.parseLong(name.substring(1, name.indexOf('-'))))
                .max().orElse(0);
            long allocated = Math.max(maximum, counter == null ? 0 : counter);
            report.check(plan.entries().size() == sources.size() && plan.maximumExistingSequence() == maximum
                && plan.allocatedThrough() == allocated && plan.nextSequence() == allocated + 1,
                null, "NUMBER_PLAN_MISMATCH", "/receiveCounter");
        } catch (V2ReceiptNumbering.InvalidNumbering error) {
            for (var problem : error.problems()) {
                report.fail(problem.sourcePosition(), problem.code().name(),
                    problem.sourcePosition() == null ? "/receiveCounter" : "/metadata/name");
            }
        }
        report.end(previous);
    }

    private static void verifyReceived(List<Unstructured> sources, Map<String, String> activities, Section report) {
        for (int i = 0; i < sources.size(); i++) {
            int row = i + 1;
            var source = sources.get(i);
            JsonNode before = JSON.valueToTree(source.getData());
            int previous = report.start();
            try {
                String sourceName = text(before, "/metadata/name");
                var number = V2ReceiptNumbering.plan(java.util.Collections.singletonList(sourceName), null).entries().getFirst();
                var item = V2ReceivedConversion.convert(source,
                    new V2ReceivedConversion.Target("test-received-" + row, "real-sample"), number, activities);
                var fields = item.getSpec().fields();
                long expectedSequence = Long.parseLong(sourceName.substring(1, sourceName.indexOf('-')));
                report.check(item.getSpec().sequence() == expectedSequence, row, "SEQUENCE_CHANGED", "/metadata/name");
                String date = text(before, "/spec/receivedDate");
                report.check(Objects.equals(date == null ? null : date.trim(), fields.receivedDate()), row,
                    "RECEIVED_DATE_CHANGED", "/spec/receivedDate");
                report.count(date == null ? "missingDatePreserved" : "civilDatePreserved");
                verifyCreationFacts(before, item.getSpec().createdAt(), item.getSpec().createdBy(),
                    item.getMetadata().getCreationTimestamp(), row, report);
                verifyOriginalNote(before, fields.note(), row, report);
                String references = text(before, "/spec/offlineActivityName");
                if (references != null) {
                    for (String reference : references.split("、", -1)) {
                        String name = activities.get(reference.trim());
                        boolean resolved = name != null && !name.isBlank();
                        String expected = resolved ? name : "原活动信息：" + reference;
                        report.check(fields.note() != null && fields.note().contains(expected), row,
                            resolved ? "ACTIVITY_NAME_NOT_PRESERVED" : "ACTIVITY_ORIGINAL_TEXT_NOT_PRESERVED",
                            "/spec/offlineActivityName");
                        report.count(resolved ? "activityNamesPreservedAsNote" : "activityOriginalTextPreservedAsNote");
                    }
                }
                String relation = text(before, "/spec/matchReason");
                if (relation != null) {
                    report.check(fields.note() != null && fields.note().contains("原关联说明：" + relation), row,
                        "RELATION_NOTE_NOT_PRESERVED", "/spec/matchReason");
                }
            } catch (V2ReceiptNumbering.InvalidNumbering error) {
                for (var problem : error.problems()) { report.fail(row, problem.code().name(), "/metadata/name"); }
            } catch (V2ReceivedConversion.InvalidConversion error) {
                report.fail(row, error.code(), error.path());
            } finally {
                report.check(before.equals(JSON.valueToTree(source.getData())), row, "SOURCE_CHANGED", "/");
            }
            report.end(previous);
        }
    }

    private static void verifyEyeball(List<Unstructured> cards, String suppliedZone, boolean nativeSource, Section report) {
        var basis = new LinkedHashMap<String, Integer>();
        var problems = new LinkedHashMap<String, Integer>();
        var blockedRows = new ArrayList<Map<String, Object>>();
        report.data.put("basisCounts", basis);
        report.data.put("problemCounts", problems);
        report.data.put("blockedRows", blockedRows);
        report.data.put("problemMeaning", "Preflight blockers requiring review; not automatically conversion defects");
        for (int i = 0; i < cards.size(); i++) {
            int row = i + 1;
            var card = cards.get(i);
            JsonNode before = JSON.valueToTree(card.getData());
            if (!"EYEBALL".equals(text(before, "/spec/cardType"))) { continue; }
            int previous = report.start();
            var result = V2EyeballTime.inspect(card, suppliedZone).time();
            basis.merge(result.basis().name(), 1, Integer::sum);
            if (!nativeSource || text(before, "/metadata/creationTimestamp") == null) {
                report.check(result.basis() == V2EyeballTime.Basis.BROWSER_LOCAL, row,
                    "UTC_INFERRED_WITHOUT_CREATION_METADATA", "/metadata/creationTimestamp");
            }
            ZoneId sourceZone = result.basis() == V2EyeballTime.Basis.SERVER_UTC
                ? ZoneOffset.UTC : ZoneId.of(suppliedZone);
            report.check(sourceZone.getId().equals(result.sourceZone()), row,
                "TIME_BASIS_ZONE_MISMATCH", "/sourceZone");
            if (result.problem() != null) {
                problems.merge(result.problem().name(), 1, Integer::sum);
                blockedRows.add(Map.of("row", row, "code", result.problem().name()));
            } else {
                report.count("convertible");
                String date = text(before, "/spec/cardDate");
                String time = text(before, "/spec/cardTime");
                if (date != null && time != null) {
                    String start = time;
                    if (time.contains("-")) {
                        var parts = time.trim().split("-", -1);
                        report.check(parts.length == 2, row, "INVALID_ACCEPTED_RANGE", "/spec/cardTime");
                        parseTime(parts[1]); // The end must be a real clock time, even though only the start is selected.
                        start = parts[0];
                        report.check(result.basis() == V2EyeballTime.Basis.BROWSER_LOCAL, row,
                            "RANGE_INFERRED_AS_SERVER_GENERATED_TIME", "/spec/cardTime");
                        report.count("rangeStartChecked");
                    }
                    report.check(time.equals(result.originalTime()), row,
                        "ORIGINAL_CARD_TIME_CHANGED", "/spec/cardTime");
                    var utc = LocalDate.parse(date.trim()).atTime(parseTime(start)).atZone(sourceZone)
                        .withZoneSameInstant(ZoneOffset.UTC);
                    report.check(utc.toLocalDate().toString().equals(result.utcDate())
                        && formatTime(utc.toLocalTime(), start).equals(result.utcTime()), row,
                        "UTC_RESULT_MISMATCH", "/spec/cardDate,cardTime");
                } else {
                    report.check((date != null || result.utcDate() == null) && (time != null || result.utcTime() == null),
                        row, "MISSING_TIME_INVENTED", "/spec/cardDate,cardTime");
                }
            }
            report.check(before.equals(JSON.valueToTree(card.getData())), row, "SOURCE_CHANGED", "/");
            report.end(previous);
        }
    }

    private static void verifyApplications(List<Unstructured> cards, List<Unstructured> applications, Section report) {
        var snapshot = new ArrayList<>(cards);
        snapshot.addAll(applications);
        JsonNode before = JSON.valueToTree(snapshot.stream().map(Unstructured::getData).toList());
        var inspection = V2ApplicationInspection.inspect(snapshot);
        var plan = V2ApplicationDisposition.plan(inspection);
        var states = new LinkedHashMap<String, Integer>();
        var problems = new LinkedHashMap<String, Integer>();
        var blockedRows = new ArrayList<Map<String, Object>>();
        report.data.put("targetStateCounts", states);
        report.data.put("problemCounts", problems);
        report.data.put("blockedRows", blockedRows);
        report.data.put("problemMeaning", "Preflight blockers; inspection warnings resolved by approved disposition are excluded");
        for (int i = 0; i < applications.size(); i++) {
            int row = i + 1;
            JsonNode raw = JSON.valueToTree(applications.get(i).getData());
            var source = new V2SourceReader.SourceName(text(raw, "/kind"), text(raw, "/metadata/name"));
            var entry = plan.entries().stream().filter(candidate -> candidate.source().equals(source)).findFirst();
            int previous = report.start();
            if (entry.isPresent()) {
                var value = entry.get();
                states.merge(value.targetState() == null ? "BLOCKED" : value.targetState().name(), 1, Integer::sum);
                for (var problem : value.problems()) {
                    problems.merge(problem.code(), 1, Integer::sum);
                    blockedRows.add(Map.of("row", row, "code", problem.code(), "path", problem.path()));
                }
                report.count(value.targetState() == null ? "blocked" : "plannable");
            } else {
                report.count("blocked");
            }
            report.end(previous);
        }
        for (var issue : plan.sourceIssues()) { problems.merge(issue.code().name(), 1, Integer::sum); }
        report.check(before.equals(JSON.valueToTree(snapshot.stream().map(Unstructured::getData).toList())),
            null, "SOURCE_CHANGED", "/");
    }

    private static void verifySuppression(List<Unstructured> cards, Section report) {
        var reasons = new LinkedHashMap<String, Integer>();
        var rows = new ArrayList<Map<String, Object>>();
        report.data.put("reasonCounts", reasons);
        report.data.put("nonPhysicalRows", rows);
        for (int i = 0; i < cards.size(); i++) {
            int row = i + 1;
            var card = cards.get(i);
            JsonNode before = JSON.valueToTree(card.getData());
            int previous = report.start();
            V2CardSuppression.inspect(card).ifPresent(value -> {
                reasons.merge(value.reason().name(), 1, Integer::sum);
                rows.add(Map.of("row", row, "reason", value.reason().name()));
            });
            report.check(before.equals(JSON.valueToTree(card.getData())), row, "SOURCE_CHANGED", "/");
            report.end(previous);
        }
        report.data.put("nonPhysical", rows.size());
    }

    private static void verifyOriginalNote(JsonNode source, String note, int row, Section report) {
        String original = text(source, "/spec/remarks");
        if (original != null) {
            report.check(note != null && (note.equals(original) || note.startsWith(original + "\n")), row,
                "ORIGINAL_NOTE_NOT_PRESERVED", "/spec/remarks");
            report.count("originalNoteChecked");
        }
    }

    private static void verifyCreationFacts(JsonNode source, Instant createdAt, String createdBy,
                                            Instant targetCreationTime, int row, Section report) {
        String original = text(source, "/metadata/creationTimestamp");
        Instant expected = original == null ? null : Instant.parse(original);
        report.check(Objects.equals(expected, createdAt), row,
            "SOURCE_CREATION_TIME_NOT_PRESERVED", "/spec/createdAt");
        report.check(createdBy == null, row, "CREATION_AUTHOR_INVENTED", "/spec/createdBy");
        report.check(targetCreationTime == null, row,
            "TARGET_CREATION_TIME_INVENTED", "/metadata/creationTimestamp");
        report.count(original == null ? "missingCreationTimePreserved" : "sourceCreationTimePreserved");
    }

    private static List<Unstructured> sources(JsonNode fixture, String field, boolean nativeSource) {
        JsonNode array = fixture.required(field);
        assertTrue(array.isArray(), "Fixture dataset must be an array: " + field);
        var result = new ArrayList<Unstructured>();
        for (var item : array) {
            assertTrue(item.isObject(), "Fixture dataset entries must be objects: " + field);
            assertTrue(item.path("metadata").isObject() && item.path("metadata").path("name").isTextual(),
                "Fixture source must contain metadata.name");
            if (!nativeSource) {
                assertTrue(item.path("metadata").size() == 1, "CSV fixture must contain only metadata.name");
            }
            result.add(new Unstructured(JSON.convertValue(item, new TypeReference<Map<String, Object>>() { })));
        }
        return result;
    }

    private static String text(JsonNode raw, String path) {
        JsonNode value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        assertTrue(value.isTextual(), "Expected a textual fixture field at " + path);
        return value.textValue().isBlank() ? null : value.textValue();
    }

    private static LocalTime parseTime(String raw) {
        String digits = raw.trim().replace(":", "");
        return LocalTime.parse(digits, DateTimeFormatter.ofPattern(digits.length() == 6 ? "HHmmss" : "HHmm"));
    }

    private static String formatTime(LocalTime time, String original) {
        boolean seconds = original.trim().replace(":", "").length() == 6 || time.getSecond() != 0;
        return time.format(DateTimeFormatter.ofPattern(seconds ? "HH:mm:ss" : "HH:mm"));
    }

    private static final class Section {
        private final Map<String, Object> data = new LinkedHashMap<>();
        private final List<Map<String, Object>> failures = new ArrayList<>();
        private final Map<String, Integer> coverage = new LinkedHashMap<>();
        private int total;
        private int passed;

        int start() { total++; return failures.size(); }
        void end(int previous) { if (failures.size() == previous) { passed++; } }
        void count(String key) { coverage.merge(key, 1, Integer::sum); }
        void check(boolean valid, Integer row, String code, String path) { if (!valid) { fail(row, code, path); } }
        void fail(Integer row, String code, String path) {
            var failure = new LinkedHashMap<String, Object>();
            failure.put("row", row);
            failure.put("code", code);
            failure.put("path", path);
            failures.add(failure);
        }
        void finish() {
            data.put("checked", total);
            data.put("passed", passed);
            data.put("passedMeaning", "Conversion/invariant checks passed; reported preflight blockers remain separate");
            data.put("failures", failures);
            data.put("coverage", coverage);
        }
    }
}
