package com.bi1kbu.qsl.migration;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.qso.Qso;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Unstructured;

/** Opt-in field/mapping evidence only. Dependency projections do not establish stock or write Halo objects. */
class V2RealCardSampleTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INSTANCE = "native-card-test-instance";

    @Test
    void verifiesNativeCardFieldsAndTheConfirmedUnmadeBlankActivityCardExclusion() throws Exception {
        String fixtureSetting = System.getenv("QSL_V2_REAL_CARD_FIXTURE");
        assumeTrue(fixtureSetting != null && !fixtureSetting.isBlank(), "Private card fixture is not configured");
        String reportSetting = System.getenv("QSL_V2_REAL_CARD_REPORT");
        assertTrue(reportSetting != null && !reportSetting.isBlank(), "An explicit private report path is required");
        Path fixturePath = Path.of(fixtureSetting);
        Path reportPath = Path.of(reportSetting);
        assertTrue(fixturePath.isAbsolute() && reportPath.isAbsolute(), "Paths must be absolute");
        assertTrue(!fixturePath.normalize().equals(reportPath.normalize()), "Report and fixture must differ");
        assertTrue(!Files.exists(reportPath), "The report must use a new path");
        var report = new Report();
        report.data.put("scopeCode", "CARD_FIELDS_AND_EXPLICIT_MAPPING_ONLY_NOT_STOCK_OR_MIGRATION_EXECUTION");
        report.data.put("designProjection", "Name and current attachment only; synthetic IDs and zero quantity are test dependencies, not inventory decisions");
        report.data.put("stockVerified", false);
        report.data.put("migrationExecuted", false);
        report.data.put("relatedApplicationsAndReceivedLinksVerified", false);
        report.data.put("blankOfflineRule", "Ignore only definitely unmade blank activity cards; made cards remain physical and consume stock");
        report.data.put("rowConvention", "One-based position in the named native fixture array; no source names or field values are reported");
        byte[] original = Files.readAllBytes(fixturePath);
        try {
            var fixture = JSON.readTree(original);
            require("HALO_NATIVE".equals(text(fixture, "/sourceFormat")), "NATIVE_FIXTURE_REQUIRED");
            verify(fixture, report);
        } catch (Exception error) {
            report.fail("fixture", 0, error instanceof SampleCheck check ? check.code : "FIXTURE_OR_EXECUTION_ERROR");
        } finally {
            report.check(Arrays.equals(original, Files.readAllBytes(fixturePath)), "fixture", 0, "FIXTURE_CHANGED");
            report.data.put("failureCount", report.failures.size());
            report.data.put("verificationPassed", report.failures.isEmpty());
            Files.createDirectories(reportPath.getParent());
            Files.writeString(reportPath, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report.data) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        }
        assertTrue(report.failures.isEmpty(), "Native card field verification failed; see the private aggregate report");
    }

    private static void verify(JsonNode fixture, Report report) {
        var qsos = convertedQsos(sources(fixture, "qso"), report);
        var designs = designProjections(sources(fixture, "designs"), sources(fixture, "attachments"), report);
        var cards = sources(fixture, "cards");
        require(fixture.path("activities").isObject(), "ACTIVITY_NAMES_REQUIRED");
        Map<String, String> activities = JSON.convertValue(fixture.path("activities"), new TypeReference<>() { });
        String zone = text(fixture, "/browserTimeZone");
        require(zone != null, "BROWSER_TEST_ZONE_REQUIRED");
        report.data.put("timeZoneEvidence", "Explicit fixture input, not captured from an executing browser");
        report.data.put("sourceCardRows", cards.size());
        if (!report.failures.isEmpty()) { return; }
        int convertedRows = 0;
        int convertedCards = 0;
        int nonPhysicalRows = 0;
        int ignoredRows = 0;
        int retainedBlankRows = 0;
        var typeCounts = new LinkedHashMap<String, Integer>();
        var stageCounts = new LinkedHashMap<String, Integer>();
        var ignored = new ArrayList<Map<String, Object>>();
        report.data.put("ignoredSourceRows", ignored);
        for (int i = 0; i < cards.size(); i++) {
            int row = i + 1;
            var source = cards.get(i);
            JsonNode before = raw(source);
            int previousFailures = report.failures.size();
            try {
                var selection = V2CardSelection.inspect(source, activities);
                var destinations = new LinkedHashMap<String, V2CardConversion.Destination>();
                if (selection.disposition() == V2CardSelection.Disposition.PHYSICAL) {
                    for (String version : V2ApplicationInspection.versions(text(before, "/spec/cardVersion"))) {
                        require(designs.containsKey(version), "CARD_DESIGN_REFERENCE_UNRESOLVED");
                        destinations.put(version, new V2CardConversion.Destination(
                            "card-sample-" + row + "-" + (destinations.size() + 1), designs.get(version)));
                    }
                }
                var target = new V2CardConversion.Target(text(before, "/metadata/name"), INSTANCE,
                    null, zone, destinations, qsos, activities);
                var result = V2CardConversion.convert(source, target);
                require(selection.equals(result.selection()), "CARD_CONVERSION_AND_STOCK_SELECTION_DISAGREE");
                if (selection.disposition() == V2CardSelection.Disposition.IGNORED) {
                    require(result.cards().isEmpty() && result.suppression() == null && result.eyeballTime() == null
                        && selection.ignoreReason() == V2CardSelection.IgnoreReason.UNMADE_OFFLINE_ACTIVITY_WITHOUT_CALLSIGN,
                        "IGNORED_CARD_RESULT_OR_REASON_CHANGED");
                    ignoredRows++;
                    ignored.add(Map.of("row", row, "reason", selection.ignoreReason().name()));
                    continue;
                }
                if (selection.disposition() == V2CardSelection.Disposition.NON_PHYSICAL) {
                    require(result.cards().isEmpty() && selection.suppression().equals(result.suppression())
                        && result.eyeballTime() == null, "NON_PHYSICAL_CARD_CREATED");
                    nonPhysicalRows++;
                    continue;
                }
                require(result.suppression() == null && result.cards().size() == destinations.size(), "SPLIT_CARD_COUNT_CHANGED");
                require(result.cards().stream().map(V2CardConversion.Converted::cardVersion).toList()
                    .equals(List.copyOf(destinations.keySet())), "SPLIT_VERSION_ORDER_CHANGED");
                for (var value : result.cards()) {
                    verifyCard(before, value.card(), destinations.get(value.cardVersion()), qsos, activities,
                        result.eyeballTime(), report, row);
                    typeCounts.merge(value.card().type().name(), 1, Integer::sum);
                    stageCounts.merge(value.card().getSpec().stage().name(), 1, Integer::sum);
                }
                if (report.failures.size() == previousFailures) {
                    convertedRows++;
                    convertedCards += result.cards().size();
                    if (selection.type() == Card.Type.EYEBALL_OFFLINE && text(before, "/spec/callSign") == null) {
                        require(selection.lifecycle().made(), "EXPECTED_MADE_BLANK_ACTIVITY_CARD_WAS_UNMADE");
                        retainedBlankRows++;
                    }
                }
            } catch (V2CardConversion.InvalidConversion error) {
                report.fail("cards", row, error.code());
            } catch (V2CardSelection.InvalidSelection error) {
                report.fail("cards", row, error.code());
            } catch (Exception error) {
                report.fail("cards", row, error instanceof SampleCheck check ? check.code : "CARD_CONVERSION_OR_MAPPING_ERROR");
            } finally {
                report.check(before.equals(raw(source)), "cards", row, "SOURCE_CARD_CHANGED");
            }
        }
        report.data.put("convertedSourceRows", convertedRows);
        report.data.put("convertedPhysicalCards", convertedCards);
        report.data.put("nonPhysicalRowsWithNoCards", nonPhysicalRows);
        report.data.put("ignoredUnmadeBlankActivityRows", ignoredRows);
        report.data.put("retainedMadeBlankActivityRows", retainedBlankRows);
        report.data.put("convertedTypeCounts", typeCounts);
        report.data.put("convertedStageCounts", stageCounts);
        report.check(cards.size() == 432 && convertedRows == 337 && convertedCards == 374
            && nonPhysicalRows == 14 && ignoredRows == 81 && retainedBlankRows == 79,
            "cards", 0, "EXPECTED_CARD_DISPOSITION_COUNTS_CHANGED");
    }

    private static Map<String, Qso> convertedQsos(List<Unstructured> sources, Report report) {
        var result = new LinkedHashMap<String, Qso>();
        for (int i = 0; i < sources.size(); i++) {
            int row = i + 1;
            var source = sources.get(i);
            JsonNode before = raw(source);
            try {
                String id = text(before, "/metadata/name");
                require(id != null && !result.containsKey(id), "QSO_IDENTITY_UNRESOLVED");
                result.put(id, V2QsoConversion.convert(source,
                    new V2QsoConversion.Target("qso-sample-" + row, INSTANCE, "sample-default-activity", null)));
            } catch (V2QsoConversion.InvalidConversion error) {
                report.fail("qso", row, error.code());
            } catch (Exception error) {
                report.fail("qso", row, error instanceof SampleCheck check ? check.code : "QSO_DEPENDENCY_ERROR");
            } finally {
                report.check(before.equals(raw(source)), "qso", row, "SOURCE_QSO_CHANGED");
            }
        }
        report.data.put("convertedQsoDependencies", result.size());
        report.check(result.size() == 315, "qso", 0, "EXPECTED_QSO_DEPENDENCY_COUNT_CHANGED");
        return result;
    }

    private static Map<String, CardDesign> designProjections(List<Unstructured> designs,
                                                             List<Unstructured> attachments, Report report) {
        var images = new LinkedHashMap<String, CardImage>();
        for (int i = 0; i < attachments.size(); i++) {
            int row = i + 1;
            JsonNode before = raw(attachments.get(i));
            try {
                require("storage.halo.run/v1alpha1".equals(text(before, "/apiVersion"))
                    && "Attachment".equals(text(before, "/kind")), "ATTACHMENT_IDENTITY_MISMATCH");
                String id = text(before, "/metadata/name");
                String permalink = text(before, "/status/permalink");
                require(id != null && permalink != null && !images.containsKey(id), "ATTACHMENT_REFERENCE_UNRESOLVED");
                String path = URI.create(permalink).getRawPath();
                require(path != null && !path.isBlank(), "ATTACHMENT_PATH_REQUIRED");
                images.put(id, new CardImage(id, path));
            } catch (Exception error) {
                report.fail("attachments", row, error instanceof SampleCheck check ? check.code : "ATTACHMENT_PROJECTION_ERROR");
            } finally {
                report.check(before.equals(raw(attachments.get(i))), "attachments", row, "SOURCE_ATTACHMENT_CHANGED");
            }
        }
        var result = new LinkedHashMap<String, CardDesign>();
        for (int i = 0; i < designs.size(); i++) {
            int row = i + 1;
            JsonNode before = raw(designs.get(i));
            try {
                require((V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(before, "/apiVersion"))
                    && "StationCard".equals(text(before, "/kind")), "DESIGN_IDENTITY_MISMATCH");
                String version = text(before, "/spec/cardVersion");
                CardImage image = images.get(text(before, "/spec/imageAttachmentName"));
                require(version != null && !result.containsKey(version.trim()) && image != null, "DESIGN_IMAGE_REFERENCE_UNRESOLVED");
                var design = new CardDesign();
                design.setMetadata(RequestIdentity.metadata("design-sample-" + row));
                // Card conversion needs identity/name/image only. Zero is a test placeholder, never a stock result.
                design.setSpec(new CardDesign.Spec(INSTANCE, version, new CardDesign.Usages(false, false, false),
                    null, false, false, 1L, 0, null, null, null, null));
                design.setImage(image);
                result.put(version.trim(), design);
            } catch (Exception error) {
                report.fail("designs", row, error instanceof SampleCheck check ? check.code : "DESIGN_PROJECTION_ERROR");
            } finally {
                report.check(before.equals(raw(designs.get(i))), "designs", row, "SOURCE_DESIGN_CHANGED");
            }
        }
        report.data.put("designNameImageDependencies", result.size());
        report.data.put("attachmentMetadataReferences", images.size());
        report.data.put("attachmentFilesVerifiedHere", false);
        report.check(result.size() == 8 && images.size() == 8, "designs", 0, "EXPECTED_EIGHT_IMAGE_DEPENDENCIES");
        return result;
    }

    private static void verifyCard(JsonNode source, Card card, V2CardConversion.Destination target,
                                   Map<String, Qso> qsos, Map<String, String> activities,
                                   V2EyeballTime.Plan time, Report report, int row) {
        var spec = card.getSpec();
        report.check(target.targetId().equals(card.getMetadata().getName()) && INSTANCE.equals(spec.callsignId())
            && target.design().getMetadata().getName().equals(spec.cardDesignId())
            && target.design().getSpec().name().equals(spec.designName()) && target.design().getImage().equals(card.getImage()),
            "cards", row, "TARGET_IDENTITY_DESIGN_OR_IMAGE_CHANGED");
        String created = text(source, "/metadata/creationTimestamp");
        report.check(Objects.equals(created == null ? null : Instant.parse(created), spec.createdAt())
            && spec.createdBy() == null && spec.updatedBy() == null && spec.updatedAt() == null
            && card.getMetadata().getCreationTimestamp() == null, "cards", row, "HISTORICAL_CREATION_FACTS_CHANGED");
        report.check(!spec.released() && !spec.deleted() && spec.release() == null && spec.deletion() == null
            && card.getPendingAudit() == null && card.getVoiding() == null && card.getApplicationSource() == null
            && card.getReceivedReply() == null && card.getReceivedLinks().isEmpty(), "cards", row, "UNRESOLVED_ACTION_OR_RELATION_INVENTED");
        boolean made = flag(source, "cardIssued") || flag(source, "envelopePrinted")
            || flag(source, "cardSent") || flag(source, "receiptConfirmed");
        report.check(spec.stage() == (made ? Card.Stage.MADE : Card.Stage.CREATION)
            && (made ? new Card.Production(null, null, null).equals(card.getProduction()) : card.getProduction() == null),
            "cards", row, "PRODUCTION_FACTS_CHANGED");
        if (card.type() == Card.Type.QSL) {
            String qsoReference = text(source, "/spec/qsoRecordName");
            Qso qso = qsos.get(qsoReference == null ? null : qsoReference.trim());
            report.check(qso != null && spec.qsoSnapshots().equals(List.of(new Card.QsoSnapshot(qso.getMetadata().getName(),
                qso.getSpec().activityId(), qso.getSpec().fields(), qso.getActivityName())))
                && card.getEyeball() == null && time == null, "cards", row, "QSO_SNAPSHOT_MAPPING_CHANGED");
        } else {
            var fields = card.getEyeball().fields();
            report.check(spec.qsoSnapshots().isEmpty() && card.getEyeball().exchangeId() == null
                && fields.stationCallsign() == null && fields.location() == null && time != null
                && Objects.equals(rawText(source, "/spec/cardDate"), time.time().originalDate())
                && Objects.equals(rawText(source, "/spec/cardTime"), time.time().originalTime())
                && Objects.equals(fields.exchangeDate(), time.time().utcDate())
                && Objects.equals(fields.exchangeTime(), time.time().utcTime())
                && Objects.equals(fields.message(), text(source, "/spec/cardRemarks")), "cards", row, "EYEBALL_SNAPSHOT_MAPPING_CHANGED");
            String call = text(source, "/spec/callSign");
            report.check(Objects.equals(call == null ? null : call.trim().toUpperCase(java.util.Locale.ROOT), fields.call()),
                "cards", row, "EYEBALL_CALLSIGN_CHANGED");
        }
        if (card.type() == Card.Type.EYEBALL_OFFLINE) {
            report.check(card.getPostalDelivery() == null && new Card.Handover(made ? Card.HandoverStatus.UNKNOWN
                : Card.HandoverStatus.NOT_HANDED_OVER, null, null, null, null).equals(card.getHandover()),
                "cards", row, "OFFLINE_HANDOVER_FACTS_CHANGED");
            String activity = text(source, "/spec/offlineActivityName");
            report.check(Objects.equals(activity == null ? null : activities.get(activity.trim()), card.getEyeball().occasion()),
                "cards", row, "OFFLINE_OCCASION_CHANGED");
        } else {
            boolean sent = flag(source, "cardSent") || flag(source, "receiptConfirmed");
            var expected = sent ? new Card.PostalDelivery(null, flag(source, "receiptConfirmed")
                ? new Card.PostalReceipt(null, null, null, null) : null, List.of()) : null;
            report.check(Objects.equals(expected, card.getPostalDelivery()) && card.getHandover() == null,
                "cards", row, "POSTAL_RESULT_OR_UNKNOWN_DETAILS_CHANGED");
        }
        String note = card.getNote() == null ? null : card.getNote().text();
        report.check(card.getNote() == null || card.getNote().actor() == null && card.getNote().at() == null,
            "cards", row, "NOTE_AUTHOR_OR_TIME_INVENTED");
        for (String field : List.of("businessRemarks", "createdRemarks", "sentRemarks", "receivedRemarks",
            "publicReceiptRemarks", "cardIssuedAt", "sentAt", "receivedAt")) {
            String original = text(source, "/spec/" + field);
            report.check(original == null || note != null && note.contains(original), "cards", row, "ORIGINAL_BUSINESS_TEXT_NOT_PRESERVED");
        }
        if (card.type() == Card.Type.QSL) {
            String message = text(source, "/spec/cardRemarks");
            report.check(message == null || note != null && note.contains(message), "cards", row, "ORIGINAL_QSL_CARD_MESSAGE_NOT_PRESERVED");
        }
    }

    private static List<Unstructured> sources(JsonNode fixture, String field) {
        require(fixture.path(field).isArray(), "FIXTURE_ARRAY_REQUIRED");
        var result = new ArrayList<Unstructured>();
        for (var value : fixture.path(field)) {
            require(value.isObject(), "FIXTURE_OBJECT_REQUIRED");
            result.add(new Unstructured(JSON.convertValue(value, new TypeReference<Map<String, Object>>() { })));
        }
        return result;
    }

    private static JsonNode raw(Unstructured source) { return JSON.valueToTree(source.getData()); }
    private static boolean flag(JsonNode source, String field) { return source.at("/spec/" + field).asBoolean(false); }

    private static String text(JsonNode node, String pointer) {
        String value = rawText(node, pointer);
        return value == null || value.isBlank() ? null : value;
    }

    private static String rawText(JsonNode node, String pointer) {
        var field = node.at(pointer);
        if (field.isMissingNode() || field.isNull()) { return null; }
        require(field.isTextual(), "FIXTURE_FIELD_TYPE_INVALID");
        return field.textValue();
    }

    private static void require(boolean valid, String code) { if (!valid) { throw new SampleCheck(code); } }
    private static final class SampleCheck extends RuntimeException {
        private final String code;
        private SampleCheck(String code) { super(code); this.code = code; }
    }

    private static final class Report {
        private final Map<String, Object> data = new LinkedHashMap<>();
        private final List<Map<String, Object>> failures = new ArrayList<>();
        private Report() { data.put("failures", failures); }
        void check(boolean valid, String section, int row, String code) { if (!valid) { fail(section, row, code); } }
        void fail(String section, int row, String code) { failures.add(Map.of("section", section, "row", row, "code", code)); }
    }
}
