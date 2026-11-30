package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.callsign.CallsignProfile;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class ApiModels {
    private ApiModels() {
    }

    public record CreateInstance(String requestId, String callsign) {
    }

    public record DefaultActivity(String activityId, String name) {
    }

    public record EditProfile(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version,
        String callsign, String grid, String address, String recipient, String postalCode,
        String country, String phone, String email, String addressEn, String recipientEn,
        String postalCodeEn, String countryEn, String phoneEn, String emailEn) {
    }

    public record Instance(String callsignId, String callsign, String ownerUsername,
                           Instant createdAt, DefaultActivity defaultActivity, InstancePermissions permissions,
                           long version, CallsignProfile profile, String updatedBy,
                           Instant updatedAt, boolean auditPending, boolean blocked) {
    }

    public record IncompleteInstance(String callsignId, String callsign, String ownerUsername,
                                     Instant createdAt) {
    }

    public record InstancePermissions(boolean p01Operate, boolean p01Manage, boolean p02Operate,
                                      boolean p02Manage, boolean p03Operate, boolean p03Manage,
                                      boolean manageGrants, boolean readAudit, boolean viewDeletedCards,
                                      boolean readReceiptLink, boolean p01AuditRecovery,
                                      boolean p02AuditRecovery, boolean p03AuditRecovery,
                                      boolean canContinueCards, boolean canManageExistingCards) {
        public InstancePermissions(boolean p01Operate, boolean p01Manage, boolean p02Operate,
                                   boolean p02Manage, boolean p03Operate, boolean p03Manage,
                                   boolean manageGrants, boolean readAudit, boolean viewDeletedCards,
                                   boolean readReceiptLink, boolean p01AuditRecovery,
                                   boolean p02AuditRecovery, boolean p03AuditRecovery) {
            this(p01Operate, p01Manage, p02Operate, p02Manage, p03Operate, p03Manage,
                manageGrants, readAudit, viewDeletedCards, readReceiptLink, p01AuditRecovery,
                p02AuditRecovery, p03AuditRecovery, p03Operate, p03Manage);
        }
    }

    public record Instances(List<Instance> items, List<IncompleteInstance> incompleteItems,
                            boolean canCreate, boolean canManageSiteGrants, boolean canManageSiteGovernance,
                            boolean canManageCrossParcels) {
        public Instances(List<Instance> items, List<IncompleteInstance> incompleteItems,
                         boolean canCreate, boolean canManageSiteGrants, boolean canManageSiteGovernance) {
            this(items, incompleteItems, canCreate, canManageSiteGrants, canManageSiteGovernance,
                canManageSiteGovernance);
        }
    }

    public record CreateQso(String requestId, String qsoDate, String timeOn,
                            String stationCallsign, String call, String mode, String band,
                            String freq, String myCity, String myGridsquare, String qth,
                            String address, String gridsquare, String callSubject, String myRig,
                            String myAntenna, String myFeedline, String txPwr, String rig,
                            String antenna, String feedline, String rxPwr, String activityId, QsoDetails.Input details,
                            Boolean confirmFrequencyConflict,
                            @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long activityVersion,
                            Map<String, String> contestValues, Map<String, String> regularValues) implements QsoInput.Fields {
        public CreateQso(String requestId, String qsoDate, String timeOn, String stationCallsign, String call,
                         String mode, String band, String freq, String myCity, String myGridsquare, String qth,
                         String address, String gridsquare, String callSubject, String myRig, String myAntenna,
                         String myFeedline, String txPwr, String rig, String antenna, String feedline, String rxPwr,
                         String activityId, QsoDetails.Input details, Boolean confirmFrequencyConflict,
                         Long activityVersion, Map<String, String> contestValues) {
            this(requestId, qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare, qth,
                address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna, feedline, rxPwr,
                activityId, details, confirmFrequencyConflict, activityVersion, contestValues, null);
        }
        public CreateQso(String requestId, String qsoDate, String timeOn, String stationCallsign, String call,
                         String mode, String band, String freq, String myCity, String myGridsquare, String qth,
                         String address, String gridsquare, String callSubject, String myRig, String myAntenna,
                         String myFeedline, String txPwr, String rig, String antenna, String feedline, String rxPwr,
                         String activityId, QsoDetails.Input details, Boolean confirmFrequencyConflict) {
            this(requestId, qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare, qth,
                address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna, feedline,
                rxPwr, activityId, details, confirmFrequencyConflict, null, null);
        }
        public CreateQso(String requestId, String qsoDate, String timeOn,
                            String stationCallsign, String call, String mode, String band,
                            String freq, String myCity, String myGridsquare, String qth,
                            String address, String gridsquare, String callSubject, String myRig,
                            String myAntenna, String myFeedline, String txPwr, String rig,
                            String antenna, String feedline, String rxPwr, String activityId) {
            this(requestId, qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare, qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna, feedline, rxPwr, activityId, null, false);
        }
    }

    public record EditQso(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version,
        String qsoDate, String timeOn, String stationCallsign, String call, String mode, String band,
        String freq, String myCity, String myGridsquare, String qth, String address, String gridsquare,
        String callSubject, String myRig, String myAntenna, String myFeedline, String txPwr,
        String rig, String antenna, String feedline, String rxPwr, QsoDetails.Input details,
        Boolean confirmFrequencyConflict, Boolean confirmIncomplete) implements QsoInput.Fields {
        public EditQso(Long version, String qsoDate, String timeOn, String stationCallsign, String call,
                       String mode, String band, String freq, String myCity, String myGridsquare,
                       String qth, String address, String gridsquare, String callSubject, String myRig,
                       String myAntenna, String myFeedline, String txPwr, String rig, String antenna,
                       String feedline, String rxPwr, QsoDetails.Input details, Boolean confirmFrequencyConflict) {
            this(version, qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare,
                qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna,
                feedline, rxPwr, details, confirmFrequencyConflict, false);
        }
        public EditQso(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version,
        String qsoDate, String timeOn, String stationCallsign, String call, String mode, String band,
        String freq, String myCity, String myGridsquare, String qth, String address, String gridsquare,
        String callSubject, String myRig, String myAntenna, String myFeedline, String txPwr,
        String rig, String antenna, String feedline, String rxPwr) {
            this(version, qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare, qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna, feedline, rxPwr, null, false);
        }
    }

    // eQSL persists this view as a frozen QSO; explicit unknowns must also be legal in Halo's storage schema.
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record QsoView(String qsoId, String callsignId,
                          @Schema(nullable = true) String activityId, @Schema(nullable = true) String qsoDate,
                          @Schema(nullable = true) String timeOn, @Schema(nullable = true) String stationCallsign,
                          @Schema(nullable = true) String call, @Schema(nullable = true) String mode,
                          @Schema(nullable = true) String band, @Schema(nullable = true) String freq,
                          @Schema(nullable = true) String myCity, @Schema(nullable = true) String myGridsquare,
                          @Schema(nullable = true) String qth, @Schema(nullable = true) String address,
                          @Schema(nullable = true) String gridsquare, @Schema(nullable = true) String createdBy,
                          @Schema(nullable = true) Instant createdAt, long version,
                          @Schema(nullable = true) String updatedBy, @Schema(nullable = true) Instant updatedAt,
                          boolean auditPending, @Schema(nullable = true) String callSubject,
                          @Schema(nullable = true) String myRig, @Schema(nullable = true) String myAntenna,
                          @Schema(nullable = true) String myFeedline, @Schema(nullable = true) String txPwr,
                          @Schema(nullable = true) String rig, @Schema(nullable = true) String antenna,
                          @Schema(nullable = true) String feedline, @Schema(nullable = true) String rxPwr,
                          boolean referencePending, List<String> referenceWarnings,
                          @Schema(nullable = true) String contactProfileId, @Schema(nullable = true) String activityName,
                          boolean deleted, boolean cardSuppressed, boolean cardSuppressionPending,
                          @Schema(nullable = true) QsoDetails.Input details,
                          @Schema(nullable = true) com.bi1kbu.qsl.qso.ImportOrigin importOrigin) {
        public static QsoView from(Qso qso) {
            var spec = qso.getSpec();
            var fields = spec.fields();
            return new QsoView(qso.getMetadata().getName(), spec.callsignId(), spec.activityId(),
                fields.qsoDate() == null ? null : fields.qsoDate().toString(), fields.timeOn(),
                fields.stationCallsign(), fields.call(),
                fields.mode(), fields.band(), fields.freq() == null ? null : fields.freq().toPlainString(), fields.myCity(),
                fields.myGridsquare(), fields.qth(), fields.address(), fields.gridsquare(),
                spec.createdBy(), spec.createdAt(), qso.getMetadata().getVersion(),
                spec.updatedBy(), spec.updatedAt(), qso.getPendingAudit() != null, fields.callSubject(),
                fields.myRig(), fields.myAntenna(), fields.myFeedline(),
                fields.txPwr() == null ? null : fields.txPwr().toPlainString(), fields.rig(),
                fields.antenna(), fields.feedline(), fields.rxPwr() == null ? null : fields.rxPwr().toPlainString(),
                qso.getPendingReference() != null, qso.getReferenceWarnings(), qso.getContactProfileId(),
                qso.getActivityName(), qso.getDeleted(), qso.getCardSuppressed(), qso.cardSuppressionPending(), QsoDetails.Input.from(fields.details()),
                qso.getImportOrigin());
        }
    }

    public record QsoTag(String source, String label) {
    }

    public record QsoRecord(@JsonUnwrapped QsoView qso,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> activityTags,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<QsoTag> dynamicTags,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> unavailableTagSources) {
    }

    public record Qsos(List<QsoView> items, int page, int size, long total,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, List<String>> activityTags,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, List<QsoTag>> dynamicTags,
                       @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> unavailableTagSources) {
        public Qsos(List<QsoView> items, int page, int size, long total) {
            this(items, page, size, total, Map.of());
        }

        public Qsos(List<QsoView> items, int page, int size, long total, Map<String, List<String>> activityTags) {
            this(items, page, size, total, activityTags, Map.of(), List.of());
        }
    }

    public record Error(int status, String message) {
    }
}
