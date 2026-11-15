package com.bi1kbu.qsl.migration;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.CardApplication.State;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;

/**
 * Opt-in evidence for the eight native designs, using the confirmed shared physical-card selection.
 * Unmade blank activity cards are excluded; made cards retain consumption under the approved total floor.
 * No network, filesystem image checks or Halo writes.
 */
class V2RealDesignSampleTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    @Test
    void convertsNativeDesignsAndReportsPhysicalCountBlockersSeparately() throws Exception {
        String fixtureSetting = System.getenv("QSL_V2_REAL_DESIGN_FIXTURE");
        assumeTrue(fixtureSetting != null && !fixtureSetting.isBlank(), "Private design fixture is not configured");
        String reportSetting = System.getenv("QSL_V2_REAL_DESIGN_REPORT");
        assertTrue(reportSetting != null && !reportSetting.isBlank(), "An explicit private report path is required");
        Path fixturePath = Path.of(fixtureSetting);
        Path reportPath = Path.of(reportSetting);
        assertTrue(fixturePath.isAbsolute() && reportPath.isAbsolute(), "Paths must be absolute");
        assertTrue(!Files.exists(reportPath), "The report must use a new path");
        assertTrue(!fixturePath.normalize().equals(reportPath.normalize()), "Report and fixture must differ");

        var report = new Report();
        report.data.put("scopeCode", "CONFIRMED_UNMADE_BLANK_ACTIVITY_EXCLUSION_TARGET_STOCK_PREFLIGHT");
        byte[] original = Files.readAllBytes(fixturePath);
        try {
            JsonNode fixture = JSON.readTree(original);
            require("HALO_NATIVE".equals(text(fixture, "/sourceFormat")), "NATIVE_FIXTURE_REQUIRED");
            verify(fixture, report);
        } catch (Exception error) {
            // Parser and library exception messages can contain source values; keep only a fixed code.
            report.fail("fixtureFailures", 0, error instanceof SampleCheck check
                ? check.code : "FIXTURE_OR_EXECUTION_ERROR");
        } finally {
            report.check(Arrays.equals(original, Files.readAllBytes(fixturePath)),
                "fixtureFailures", 0, "FIXTURE_CHANGED");
            report.data.put("failureCount", report.failureCount);
            Files.createDirectories(reportPath.getParent());
            Files.writeString(reportPath, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report.data) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        }
        assertTrue(report.failureCount == 0, "Native design verification failed; see the private aggregate report");
    }

    private static void verify(JsonNode fixture, Report report) throws Exception {
        var designs = sources(fixture, "designs");
        var cards = sources(fixture, "cards");
        var applications = sources(fixture, "applications");
        var attachments = sources(fixture, "attachments");
        report.data.put("designCount", designs.size());
        report.data.put("attachmentCount", attachments.size());
        report.data.put("cardRecordCount", cards.size());
        report.check(designs.size() == 8, "fixtureFailures", 0, "EXPECTED_EIGHT_DESIGNS");
        report.check(attachments.size() == 8, "fixtureFailures", 0, "EXPECTED_EIGHT_ATTACHMENTS");
        require(fixture.path("activities").isObject(), "ACTIVITY_NAMES_REQUIRED");
        Map<String, String> activityNames = JSON.convertValue(fixture.path("activities"), new TypeReference<>() { });

        JsonNode before = JSON.valueToTree(fixture);
        var designRows = new LinkedHashMap<String, Integer>();
        var occupied = new LinkedHashMap<String, Long>();
        for (int i = 0; i < designs.size(); i++) {
            String version = text(raw(designs.get(i)), "/spec/cardVersion");
            require(version != null, "DESIGN_VERSION_REQUIRED");
            require(designRows.putIfAbsent(version.trim(), i + 1) == null, "DUPLICATE_DESIGN_VERSION");
            occupied.put(version.trim(), 0L);
        }
        int suppressed = 0;
        int ignored = 0;
        int originalPhysicalCards = 0;
        var ignoredRows = new ArrayList<Map<String, Object>>();
        report.data.put("ignoredSourceRows", ignoredRows);
        for (int i = 0; i < cards.size(); i++) {
            var card = cards.get(i);
            JsonNode cardBefore = raw(card);
            try {
                var selection = V2CardSelection.inspect(card, activityNames);
                if (selection.disposition() == V2CardSelection.Disposition.NON_PHYSICAL) { suppressed++; continue; }
                var versions = V2ApplicationInspection.versions(text(cardBefore, "/spec/cardVersion"));
                originalPhysicalCards += versions.size();
                if (selection.disposition() == V2CardSelection.Disposition.IGNORED) {
                    ignored++;
                    ignoredRows.add(Map.of("row", i + 1, "reason", selection.ignoreReason().name()));
                    continue;
                }
                report.check(!versions.isEmpty(), "cardFailures", i + 1, "PHYSICAL_CARD_VERSION_REQUIRED");
                for (String version : versions) {
                    if (!occupied.containsKey(version)) {
                        report.fail("cardFailures", i + 1, "CARD_DESIGN_UNRESOLVED");
                    } else {
                        occupied.merge(version, 1L, Long::sum);
                    }
                }
            } catch (V2CardSelection.InvalidSelection error) {
                report.fail("cardFailures", i + 1, error.code());
            } catch (Exception error) {
                report.fail("cardFailures", i + 1, "CARD_SELECTION_ERROR");
            } finally {
                report.check(cardBefore.equals(raw(card)), "cardFailures", i + 1, "SOURCE_CARD_CHANGED");
            }
        }
        report.data.put("nonPhysicalCardRecordCount", suppressed);
        report.data.put("ignoredUnmadeBlankActivityRows", ignored);
        report.data.put("originalPhysicalCardCount", originalPhysicalCards);
        long targetOccupied = occupied.values().stream().mapToLong(Long::longValue).sum();
        report.data.put("occupiedPhysicalCardCount", targetOccupied);
        report.check(suppressed == 14 && ignored == 81 && originalPhysicalCards == 455 && targetOccupied == 374,
            "fixtureFailures", 0, "EXPECTED_CARD_SELECTION_COUNTS_CHANGED");
        if (!verifyNoReservations(cards, applications, report) || report.failureCount != 0) { return; }

        var client = mock(ReactiveExtensionClient.class);
        var imageService = new CardImageService(client);
        var attachmentMap = new LinkedHashMap<String, Attachment>();
        for (var source : attachments) {
            var node = raw(source);
            require("storage.halo.run/v1alpha1".equals(text(node, "/apiVersion"))
                && "Attachment".equals(text(node, "/kind")), "ATTACHMENT_IDENTITY_REQUIRED");
            String id = text(node, "/metadata/name");
            require(id != null && !attachmentMap.containsKey(id), "DUPLICATE_ATTACHMENT_IDENTITY");
            Attachment attachment = JSON.treeToValue(node, Attachment.class);
            attachmentMap.put(id, attachment);
            when(client.fetch(Attachment.class, id)).thenReturn(Mono.just(attachment));
        }
        int converted = 0;
        int adjusted = 0;
        int imagesChecked = 0;
        var results = new ArrayList<Map<String, Object>>();
        report.data.put("designRows", results);
        for (int i = 0; i < designs.size(); i++) {
            int row = i + 1;
            var source = designs.get(i);
            JsonNode original = raw(source);
            String version = text(original, "/spec/cardVersion");
            long used = occupied.get(version.trim());
            var result = new LinkedHashMap<String, Object>();
            result.put("row", row);
            result.put("occupiedCards", used);
            result.put("reservedCards", 0);
            results.add(result);
            try {
                String attachmentName = text(original, "/spec/imageAttachmentName");
                Attachment attachment = attachmentMap.get(attachmentName);
                require(attachment != null && attachment.getStatus() != null, "ATTACHMENT_REFERENCE_UNRESOLVED");
                // This is the original URI's encoded path, not an invented local file location.
                String path = URI.create(attachment.getStatus().getPermalink()).getRawPath();
                var image = new CardImage(attachmentName, path);
                var view = imageService.view(image).block(Duration.ofSeconds(5));
                require(view != null && view.unavailableReason() == null && view.url() != null
                    && Objects.equals(path, view.path()) && attachmentName.equals(view.attachmentName()),
                    "ATTACHMENT_IMAGE_UNAVAILABLE");
                imagesChecked++;

                JsonNode baseNode = original.at("/spec/availableInventory");
                require(baseNode.isIntegralNumber() && baseNode.canConvertToLong(), "SOURCE_BASE_REQUIRED");
                long base = baseNode.longValue();
                result.put("sourceBase", base);
                JsonNode order = original.at("/spec/sortOrder");
                require(order.isInt(), "SOURCE_SORT_ORDER_REQUIRED");
                int sortOrder = order.intValue();
                result.put("sourceSortOrder", sortOrder);
                if (sortOrder == 4 || sortOrder == 5) {
                    report.check(used == (sortOrder == 4 ? 59 : 111), "designFailures", row,
                        "MADE_BLANK_ACTIVITY_CARD_CONSUMPTION_CHANGED");
                }
                var usages = V2CardDesignConversion.proposedUsages(source);
                boolean qsoOnly = original.at("/status/active").asBoolean(false);
                report.check(usages.equals(new CardDesign.Usages(true, !qsoOnly, true)),
                    "designFailures", row, "SOURCE_USAGES_CHANGED");
                try {
                    var convertedDesign = V2CardDesignConversion.convert(source,
                        new V2CardDesignConversion.Target("native-design-" + row, "native-test-instance",
                            usages, image, used, 0, null));
                    var design = convertedDesign.design();
                    var stock = convertedDesign.stock();
                    long expectedTotal = Math.max(base, used);
                    report.check(design.getSpec().totalQuantity() == expectedTotal && stock.targetTotal() == expectedTotal
                        && stock.blankCards() == expectedTotal - used && stock.availableCards() == expectedTotal - used
                        && stock.sourceBase() == base,
                        "designFailures", row, "STOCK_BASE_OR_OCCUPANCY_CHANGED");
                    if (base < used) {
                        report.check(sortOrder == 3 && base == 153 && used == 175
                            || sortOrder == 1 && base == 0 && used == 1, "designFailures", row,
                            "EXPECTED_STOCK_ADJUSTMENT_CHANGED");
                        report.check(stock.availableCards() == 0
                            && stock.basis() == V2StockReconciliation.Basis.RAISED_TO_OCCUPIED,
                            "designFailures", row, "APPROVED_FLOOR_MUST_NOT_ADD_BLANK_CARDS");
                        adjusted++;
                    } else {
                        report.check(stock.basis() == V2StockReconciliation.Basis.SOURCE_TOTAL,
                            "designFailures", row, "UNCHANGED_SOURCE_BASIS_REQUIRED");
                    }
                    report.check(image.equals(design.getImage()) && design.imagesForRetention().equals(List.of(image)),
                        "designFailures", row, "CURRENT_IMAGE_NOT_RETAINED");
                    String created = text(original, "/metadata/creationTimestamp");
                    report.check(Objects.equals(created == null ? null : Instant.parse(created), design.getSpec().createdAt())
                        && design.getSpec().createdBy() == null && design.getSpec().updatedBy() == null
                        && design.getSpec().updatedAt() == null && design.getMetadata().getCreationTimestamp() == null,
                        "designFailures", row, "HISTORICAL_CREATION_FACTS_CHANGED");
                    report.check(version.equals(design.getSpec().name()) && usages.equals(design.getSpec().usages())
                        && design.getSpec().isEnabled() && !design.getSpec().isDeleted()
                        && design.getSpec().designVersion() == null,
                        "designFailures", row, "DESIGN_FIELDS_CHANGED");
                    result.put("targetTotal", stock.targetTotal());
                    result.put("availableCards", stock.availableCards());
                    result.put("reconciliationBasis", stock.basis());
                    result.put("totalAdjustment", stock.targetTotal() - base);
                    converted++;
                } catch (V2CardDesignConversion.InvalidConversion error) {
                    report.fail("designFailures", row, error.code());
                }
            } catch (Exception error) {
                report.fail("designFailures", row, error instanceof SampleCheck check
                    ? check.code : "DESIGN_OR_ATTACHMENT_VERIFICATION_ERROR");
            } finally {
                report.check(original.equals(raw(source)), "designFailures", row, "SOURCE_DESIGN_CHANGED");
            }
        }
        report.data.put("convertedDesignCount", converted);
        report.data.put("physicalCountRequiredCount", 0);
        report.data.put("approvedTotalAdjustmentCount", adjusted);
        report.data.put("stockReconciliationPassed", converted == 8 && adjusted == 2 && report.failureCount == 0);
        report.data.put("physicalCountSupplied", false);
        report.data.put("attachmentMetadataVerifiedCount", imagesChecked);
        report.check(converted == 8 && adjusted == 2, "fixtureFailures", 0, "EXPECTED_EIGHT_CONVERSIONS_TWO_APPROVED_ADJUSTMENTS");
        report.check(imagesChecked == 8, "fixtureFailures", 0, "EXPECTED_EIGHT_VERIFIED_IMAGE_REFERENCES");
        report.check(before.equals(fixture), "fixtureFailures", 0, "SOURCE_FIXTURE_CHANGED");
    }

    private static boolean verifyNoReservations(List<Unstructured> cards, List<Unstructured> applications, Report report) {
        var snapshot = new ArrayList<>(cards);
        snapshot.addAll(applications);
        var plan = V2ApplicationDisposition.plan(V2ApplicationInspection.inspect(snapshot));
        report.data.put("applicationCount", applications.size());
        report.data.put("applicationUncreatedItemCount", plan.entries().stream().mapToLong(e -> e.uncreatedItems().size()).sum());
        report.check(!applications.isEmpty() && plan.entries().size() == applications.size() && plan.sourceIssues().isEmpty(),
            "applicationFailures", 0, "APPLICATION_PLAN_INCOMPLETE");
        for (int i = 0; i < plan.entries().size(); i++) {
            var entry = plan.entries().get(i);
            report.check(entry.problems().isEmpty()
                    && (entry.targetState() == State.COMPLETED || entry.targetState() == State.REJECTED)
                    && entry.uncreatedItems().isEmpty(),
                "applicationFailures", i + 1, "APPLICATION_REQUIRES_REVIEW_OR_RESERVATION");
        }
        return report.failureCount == 0;
    }

    private static List<Unstructured> sources(JsonNode fixture, String field) {
        JsonNode values = fixture.path(field);
        require(values.isArray(), "FIXTURE_ARRAY_REQUIRED");
        var result = new ArrayList<Unstructured>();
        for (var value : values) {
            require(value.isObject(), "FIXTURE_OBJECT_REQUIRED");
            result.add(new Unstructured(JSON.convertValue(value, new TypeReference<Map<String, Object>>() { })));
        }
        return result;
    }

    private static JsonNode raw(Unstructured value) { return JSON.valueToTree(value.getData()); }

    private static String text(JsonNode value, String pointer) {
        JsonNode field = value.at(pointer);
        if (field.isMissingNode() || field.isNull()) { return null; }
        require(field.isTextual(), "FIXTURE_FIELD_TYPE_INVALID");
        return field.textValue().isBlank() ? null : field.textValue();
    }

    private static void require(boolean valid, String code) {
        if (!valid) { throw new SampleCheck(code); }
    }

    private static final class SampleCheck extends RuntimeException {
        private final String code;
        private SampleCheck(String code) { super(code); this.code = code; }
    }

    private static final class Report {
        private final Map<String, Object> data = new LinkedHashMap<>();
        private final Map<String, List<Map<String, Object>>> failures = new LinkedHashMap<>();
        private int failureCount;

        void check(boolean valid, String section, int row, String code) { if (!valid) { fail(section, row, code); } }

        void fail(String section, int row, String code) {
            var list = failures.computeIfAbsent(section, key -> new ArrayList<>());
            list.add(Map.of("row", row, "code", code));
            data.put(section, list);
            failureCount++;
        }
    }
}
