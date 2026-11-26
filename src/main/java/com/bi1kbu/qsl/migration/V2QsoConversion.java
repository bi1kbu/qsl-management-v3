package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.qso.AdifValues;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.qso.QsoFields;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.Unstructured;

/** Converts one frozen 2.3.35 QSO into a new object, without writes or shared reference creation. */
public final class V2QsoConversion {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern OFFSET = Pattern.compile("(?:UTC|GMT)([+-])(\\d{1,2})(?::?(\\d{2}))?");
    private static final Pattern DECIMAL = Pattern.compile("(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)");
    private static final Pattern WATTS = Pattern.compile("([0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)\\s*(?:[Ww]|[Ww]atts?|瓦特?)?");
    private static final Pattern BAND = Pattern.compile("([0-9]+(?:\\.[0-9]+)?(?:CM|MM|M)|SUBMM)\\s*(?:BAND)?");

    private V2QsoConversion() { }

    /** stationCallsign is fixed by the confirmed plan from the old station profile or explicit review. */
    public record Target(String targetId, String callsignId, String defaultActivityId, String stationCallsign) { }

    public static Qso convert(Unstructured source, Target target) {
        return convert(source, target, false);
    }

    static Qso convert(Unstructured source, Target target, boolean deriveBands) {
        var raw = JSON.valueToTree(source.getData());
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion", 128))
            || !"QsoRecord".equals(text(raw, "/kind", 64))) {
            throw invalid("/kind", "SOURCE_IDENTITY_MISMATCH");
        }
        String sourceName = text(raw, "/metadata/name", 253);
        if (sourceName == null) { throw invalid("/metadata/name", "SOURCE_IDENTITY_REQUIRED"); }
        if (!raw.at("/spec").isObject()) { throw invalid("/spec", "SOURCE_SPEC_REQUIRED"); }
        requireTarget(target.targetId(), "targetId");
        requireTarget(target.callsignId(), "callsignId");
        requireTarget(target.defaultActivityId(), "defaultActivityId");
        String scene = text(raw, "/spec/sceneType", 32);
        if (scene != null && !"QSO".equals(scene.trim())) {
            throw invalid("/spec/sceneType", "UNSUPPORTED_SCENE");
        }

        var notes = new ArrayList<String>();
        String remarks = text(raw, "/spec/remarks", 10000);
        if (remarks != null) { notes.add(remarks); }
        var when = qsoTime(raw);
        var frequency = frequency(raw, notes);
        var txPwr = power(raw, "/spec/myRigPwr", "原我方功率", notes);
        var rxPwr = power(raw, "/spec/pwr", "原对方功率", notes);
        String operator = text(raw, "/spec/operator", 10000);
        if (operator != null) {
            if (operator.trim().matches("[A-Za-z0-9/]+")) {
                operator = operator.trim().toUpperCase(Locale.ROOT);
                if (operator.length() > 64) { throw invalid("/spec/operator", "FIELD_TOO_LONG"); }
            } else {
                notes.add("原操作员：" + operator);
                operator = null;
            }
        }
        String mode = upper(text(raw, "/spec/myRigMode", 32));
        String submode = null;
        if ("USB".equals(mode) || "LSB".equals(mode)) {
            submode = mode;
            mode = "SSB";
        }
        if (mode != null && !AdifValues.isMode(mode) && !AdifValues.isImportOnlyMode(mode)) {
            throw invalid("/spec/myRigMode", "UNSUPPORTED_MODE");
        }
        String combinedNotes = notes.isEmpty() ? null : String.join("\n", notes);
        if (combinedNotes != null && combinedNotes.length() > 10000) {
            throw invalid("/spec/remarks", "COMBINED_NOTES_TOO_LONG");
        }
        var details = details(operator, submode, text(raw, "/spec/rstSent", 64),
            text(raw, "/spec/rstRcvd", 64), combinedNotes);
        String station = target.stationCallsign();
        if (station != null && station.strip().length() > 64) {
            throw invalid("/target/stationCallsign", "FIELD_TOO_LONG");
        }
        var fields = new QsoFields(when.date(), when.time(), upper(station),
            upper(text(raw, "/spec/callSign", 64)), mode, frequency.band(), frequency.mhz(),
            text(raw, "/spec/myQth", 500), null, text(raw, "/spec/qth", 500), null, null, null,
            text(raw, "/spec/myRig", 500), text(raw, "/spec/myRigAnt", 500), null, txPwr,
            text(raw, "/spec/rig", 500), text(raw, "/spec/ant", 500), null, rxPwr, details);
        try {
            // Validate the current contract, while retaining historical text verbatim rather than
            // replacing it with the normal-entry validator's whitespace-normalized copies.
            QsoInput.validateHistorical(QsoInput.from(fields));
        } catch (ResponseStatusException error) {
            throw invalid("/spec", "TARGET_FIELDS_INVALID");
        }
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata(target.targetId()));
        qso.setSpec(new Qso.Spec(target.callsignId(), target.defaultActivityId(), deriveBands ? fields.withDerivedBands() : fields,
            null, creationTime(raw), null, null));
        qso.setBusinessRevision(RequestIdentity.digest("v2-qso", target.callsignId(), target.targetId(), sourceName));
        // autoCreated/source are old provenance, not evidence of an ImportOrigin or a physical card.
        // The migration source snapshot retains them; suppression is resolved from CardRecord separately.
        return qso;
    }

    private static QsoDetails details(String operator, String submode, String sent, String received, String notes) {
        if (operator == null && submode == null && sent == null && received == null && notes == null) { return null; }
        return new QsoDetails(operator, null, null, null, submode, null, null, sent, received,
            null, null, null, notes, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null);
    }

    private record Time(LocalDate date, String time) { }

    private static Time qsoTime(JsonNode raw) {
        String dateText = text(raw, "/spec/date", 10);
        String timeText = text(raw, "/spec/time", 8);
        String timezone = text(raw, "/spec/timezone", 128);
        LocalDate date = null;
        LocalTime time = null;
        boolean seconds = false;
        if (dateText != null) {
            try {
                if (!dateText.trim().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) { throw new DateTimeException("shape"); }
                date = LocalDate.parse(dateText.trim());
                if (date.getYear() < 1930) { throw new DateTimeException("range"); }
            } catch (DateTimeException error) { throw invalid("/spec/date", "INVALID_DATE"); }
        }
        if (timeText != null) {
            String value = timeText.trim();
            if (!value.matches("(?:[0-9]{4}(?:[0-9]{2})?|[0-9]{2}:[0-9]{2}(?::[0-9]{2})?)")) {
                throw invalid("/spec/time", "INVALID_TIME");
            }
            value = value.replace(":", "");
            seconds = value.length() == 6;
            try {
                time = LocalTime.of(Integer.parseInt(value.substring(0, 2)), Integer.parseInt(value.substring(2, 4)),
                    seconds ? Integer.parseInt(value.substring(4, 6)) : 0);
            } catch (DateTimeException error) { throw invalid("/spec/time", "INVALID_TIME"); }
        }
        if (timezone == null && (date != null || time != null)) {
            throw invalid("/spec/timezone", "TIMEZONE_REQUIRED_FOR_CONVERSION");
        }
        int offset = timezone == null ? 0 : offsetMinutes(timezone);
        if (date != null && time == null && offset != 0) {
            throw invalid("/spec/time", "LOCAL_DATE_REQUIRES_TIME");
        }
        if (time != null) {
            if (date != null) {
                var utc = date.atTime(time).minusMinutes(offset);
                date = utc.toLocalDate();
                time = utc.toLocalTime();
                if (date.getYear() < 1930 || date.getYear() > 9999) { throw invalid("/spec/date", "UTC_DATE_OUT_OF_RANGE"); }
            } else {
                time = time.minusMinutes(offset);
            }
        }
        return new Time(date, time == null ? null : time.format(DateTimeFormatter.ofPattern(seconds ? "HH:mm:ss" : "HH:mm")));
    }

    private static int offsetMinutes(String raw) {
        // These are the explicit old offset spellings, including its fixed +8 interpretation of
        // ASIA/SHANGHAI. Unknown/absent values must not inherit the old export's guessed +8 fallback.
        String value = raw.trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", "").replace('＋', '+').replace('－', '-');
        if (value.equals("UTC") || value.equals("GMT") || value.equals("Z")) { return 0; }
        if (value.equals("北京时间") || value.equals("ASIA/SHANGHAI")) { return 480; }
        var match = OFFSET.matcher(value);
        if (!match.matches()) { throw invalid("/spec/timezone", "UNKNOWN_TIMEZONE"); }
        int hour = Integer.parseInt(match.group(2));
        int minute = match.group(3) == null ? 0 : Integer.parseInt(match.group(3));
        // 2.3.35 checked these separately, so its explicit fixed offsets include +14:01..+14:59.
        if (hour > 14 || minute > 59) { throw invalid("/spec/timezone", "INVALID_TIMEZONE_OFFSET"); }
        return (hour * 60 + minute) * (match.group(1).equals("-") ? -1 : 1);
    }

    private record Frequency(BigDecimal mhz, String band) { }

    private static Frequency frequency(JsonNode raw, List<String> notes) {
        String original = text(raw, "/spec/freq", 10000);
        if (original == null) { return new Frequency(null, null); }
        String value = original.trim();
        if (DECIMAL.matcher(value).matches()) {
            var decimal = decimal(value, "/spec/freq");
            if (decimal.signum() <= 0) { throw invalid("/spec/freq", "NON_POSITIVE_FREQUENCY"); }
            return new Frequency(decimal, null);
        }
        var band = BAND.matcher(value.toUpperCase(Locale.ROOT).replaceAll("\\s+", " "));
        if (band.matches() && AdifValues.isBand(band.group(1))) {
            return new Frequency(null, band.group(1).toLowerCase(Locale.ROOT));
        }
        notes.add("原频率：" + original);
        return new Frequency(null, null);
    }

    private static BigDecimal power(JsonNode raw, String path, String label, List<String> notes) {
        String original = text(raw, path, 10000);
        if (original == null) { return null; }
        String value = original.trim();
        if (value.matches("[HhMmLl]")) {
            notes.add(label + "：" + original);
            return null;
        }
        var match = WATTS.matcher(value);
        if (!match.matches()) { throw invalid(path, "UNSUPPORTED_POWER"); }
        return decimal(match.group(1), path);
    }

    private static BigDecimal decimal(String value, String path) {
        String normalized = value.startsWith(".") ? "0" + value : value;
        if (normalized.length() > 32) { throw invalid(path, "FIELD_TOO_LONG"); }
        return new BigDecimal(normalized);
    }

    private static Instant creationTime(JsonNode raw) {
        String value = text(raw, "/metadata/creationTimestamp", 128);
        if (value == null) { return null; }
        try { return Instant.parse(value); }
        catch (DateTimeException error) { throw invalid("/metadata/creationTimestamp", "INVALID_CREATION_TIME"); }
    }

    private static String text(JsonNode raw, String path, int limit) {
        var value = raw.at(path);
        if (value.isNull() || value.isMissingNode()) { return null; }
        if (!value.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        String result = value.textValue();
        if (result.isBlank()) { return null; }
        if (result.length() > limit) { throw invalid(path, "FIELD_TOO_LONG"); }
        return result;
    }

    private static String upper(String value) {
        return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    private static void requireTarget(String value, String field) {
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw invalid("/target/" + field, "TARGET_ID_REQUIRED");
        }
    }

    private static InvalidConversion invalid(String path, String code) { return new InvalidConversion(path, code); }

    public static final class InvalidConversion extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidConversion(String path, String code) {
            super("2.3.35 QSO requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
