package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.qso.SourceIdentity;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import com.bi1kbu.qsl.qso.QsoDetails;

public final class ImportModels {
    private ImportModels() { }
    public record Confirm(Long version, ImportFormat format, String activityId,
                          String sourceLabel, boolean acknowledgeMissingIdentity,
                          String sourceLibrary, String sourceIdField) {
        public Confirm(Long version, ImportFormat format, String activityId,
                       String sourceLabel, boolean acknowledgeMissingIdentity) {
            this(version, format, activityId, sourceLabel, acknowledgeMissingIdentity, null, null);
        }
    }
    public record Continue(Long version) { }
    public record Batch(String id, Long version, String callsignId, String filename, String sha256,
                        String attachmentName, ImportFormat format, String state, String reason,
                        String activityId, String sourceLabel, String sourceLibrary,
                        String sourceIdField, String createdBy, Instant createdAt,
                        String runner, Instant confirmedAt, int total, boolean prepared,
                        boolean auditPending, Map<String, Long> counts,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<AdifDocument.Field> sourceMetadata) { }
    public record Batches(List<Batch> items, int page, int size, long total) { }
    public record Mapping(Map<String, Object> fields, List<AdifDocument.Issue> issues, List<String> missing,
                          List<AdifDocument.Field> sourceFields, List<AdifDocument.Definition> definitions) {
        public static Mapping from(AdifMapper.Mapping source) {
            Map<String, Object> values = null;
            var fields = source.fields();
            if (fields != null) {
                values = new LinkedHashMap<>();
                values.put("qsoDate", fields.qsoDate() == null ? null : fields.qsoDate().toString());
                values.put("timeOn", fields.timeOn()); values.put("stationCallsign", fields.stationCallsign());
                values.put("call", fields.call()); values.put("mode", fields.mode()); values.put("band", fields.band());
                values.put("freq", decimal(fields.freq())); values.put("myCity", fields.myCity());
                values.put("myGridsquare", fields.myGridsquare()); values.put("qth", fields.qth());
                values.put("address", fields.address()); values.put("gridsquare", fields.gridsquare());
                values.put("callSubject", fields.callSubject()); values.put("myRig", fields.myRig());
                values.put("myAntenna", fields.myAntenna()); values.put("myFeedline", fields.myFeedline());
                values.put("txPwr", fields.txPowerText()); values.put("rig", fields.rig());
                values.put("antenna", fields.antenna()); values.put("feedline", fields.feedline());
                values.put("rxPwr", fields.rxPowerText());
                values.put("details", QsoDetails.Input.from(fields.details()));
            }
            return new Mapping(values, source.issues(), source.missing(), source.sourceFields(), source.definitions());
        }
        private static String decimal(java.math.BigDecimal value) {
            return value == null ? null : value.toPlainString();
        }
    }
    public record Row(int number, Mapping mapping, boolean cannotCheckDuplicates) { }
    public record Preview(List<Row> items, int page, int size, int total,
                          List<AdifDocument.Issue> issues, List<AdifDocument.Field> headerFields,
                          List<AdifDocument.Definition> definitions, int invalid, int missingIdentity,
                          List<String> sourceFieldNames) { }
    public record Entry(int number, String state, String qsoId, String error, Instant attemptedAt,
                        Mapping mapping, Long version, boolean decisionPending,
                        SourceIdentity sourceIdentity) { }
    public record Entries(List<Entry> items, int page, int size, long total) { }
}
