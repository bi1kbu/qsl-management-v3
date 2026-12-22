package com.bi1kbu.qsl.migration;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.bi1kbu.qsl.reference.EquipmentModel;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Unstructured;

/** Private native fixture, aggregate evidence only; no Halo writes or network calls. */
class V2RealReferenceSampleTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void preservesGroupedAddressesPendingModelsAndIncompleteBureaus() throws Exception {
        String fixtureSetting = System.getenv("QSL_V2_REAL_REFERENCE_FIXTURE");
        assumeTrue(fixtureSetting != null && !fixtureSetting.isBlank(), "Private reference fixture is not configured");
        String reportSetting = System.getenv("QSL_V2_REAL_REFERENCE_REPORT");
        assertTrue(reportSetting != null && !reportSetting.isBlank(), "An explicit private report path is required");
        Path fixturePath = Path.of(fixtureSetting);
        Path reportPath = Path.of(reportSetting);
        assertTrue(fixturePath.isAbsolute() && reportPath.isAbsolute() && !Files.exists(reportPath));
        assertTrue(!fixturePath.normalize().equals(reportPath.normalize()));
        byte[] original = Files.readAllBytes(fixturePath);
        var report = new LinkedHashMap<String, Object>();
        report.put("scope", "OFFLINE_REFERENCE_CONVERSION_ONLY_NOT_MIGRATION_EXECUTION");
        report.put("migrationExecuted", false);
        String failure = null;
        try {
            JsonNode fixture = JSON.readTree(original);
            require("HALO_NATIVE".equals(fixture.path("sourceFormat").asText()), "NATIVE_FIXTURE_REQUIRED");
            addresses(sources(fixture, "addressBook"), report);
            equipment(sources(fixture, "equipmentCatalog"), report);
            bureaus(sources(fixture, "bureaus"), report);
            stationEquipment(sources(fixture, "stationEquipment"), report);
            stationProfile(sources(fixture, "stationProfiles"), report);
            migrationPreview(sources(fixture, "nativeSources"), fixture.path("browserTimeZone").asText(),
                fixture.path("serverTimeZone").asText(null), report);
            diagnosticTargetGraph(fixture, report);
        } catch (Check error) {
            failure = error.code;
        } catch (V2AddressBookConversion.InvalidConversion error) {
            failure = "ADDRESS_" + error.code();
        } catch (V2EquipmentConversion.InvalidConversion error) {
            failure = "EQUIPMENT_" + error.code();
        } catch (V2BureauConversion.InvalidConversion error) {
            failure = "BUREAU_" + error.code();
        } catch (Exception error) {
            failure = "UNEXPECTED_" + error.getClass().getSimpleName();
        } finally {
            if (!Arrays.equals(original, Files.readAllBytes(fixturePath))) { failure = "FIXTURE_CHANGED"; }
            report.put("failureCode", failure);
            report.put("verified", failure == null);
            Files.createDirectories(reportPath.getParent());
            Files.writeString(reportPath, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        }
        assertTrue(failure == null, "Reference conversion failed; see the private aggregate report");
    }

    private static void addresses(List<Unstructured> sources, Map<String, Object> report) {
        JsonNode before = JSON.valueToTree(sources);
        var groups = V2AddressBookConversion.groups(sources);
        var targets = new ArrayList<V2AddressBookConversion.Target>();
        var sourceById = new LinkedHashMap<String, JsonNode>();
        for (var source : sources) { sourceById.put(source.getMetadata().getName(), JSON.valueToTree(source.getData())); }
        int number = 0;
        for (var group : groups) {
            var addressIds = new LinkedHashMap<String, String>();
            for (var id : group.sourceIds()) { addressIds.put(id, "sample-address-" + (++number)); }
            targets.add(new V2AddressBookConversion.Target(group.subject(), "sample-profile-" + targets.size(), addressIds));
        }
        var profiles = V2AddressBookConversion.convert(sources, targets);
        int total = 0;
        int missingRecipients = 0;
        for (int i = 0; i < profiles.size(); i++) {
            var profile = profiles.get(i);
            var target = targets.stream().filter(t -> t.profileId().equals(profile.getMetadata().getName())).findFirst().orElseThrow();
            require(profile.getSpec().defaultAddressId() == null && profile.getSpec().email() == null
                && profile.getSpec().candidates().isEmpty(), "DEFAULT_EMAIL_OR_PREVIOUS_USE_INVENTED");
            for (var mapping : target.addressIdsBySource().entrySet()) {
                var raw = sourceById.get(mapping.getKey());
                var address = profile.getSpec().addresses().stream().filter(a -> a.id().equals(mapping.getValue())).findFirst().orElseThrow();
                require(Objects.equals(rawText(raw, "/spec/name"), address.recipient())
                    && Objects.equals(rawText(raw, "/spec/address"), address.addressLine2())
                    && Objects.equals(rawText(raw, "/spec/email"), address.email())
                    && Objects.equals(rawText(raw, "/spec/telephone"), address.phone())
                    && Objects.equals(rawText(raw, "/spec/postalCode"), address.postalCode())
                    && Objects.equals(rawText(raw, "/spec/destinationCountry"), address.country())
                    && Objects.equals(rawText(raw, "/spec/addressRemarks"), address.instructions()), "ADDRESS_FIELDS_MIXED_OR_CHANGED");
                require(address.createdBy() == null && address.updatedBy() == null && address.updatedAt() == null,
                    "ADDRESS_HISTORY_INVENTED");
                total++;
                if (address.recipient() == null || address.recipient().isBlank()) { missingRecipients++; }
            }
        }
        require(sources.size() == 207 && profiles.size() == 200 && total == 207 && missingRecipients == 29,
            "ADDRESS_COUNTS_CHANGED");
        require(before.equals(JSON.valueToTree(sources)), "ADDRESS_SOURCE_CHANGED");
        report.put("addressSourceRows", sources.size());
        report.put("sharedProfiles", profiles.size());
        report.put("separateAddresses", total);
        report.put("unknownRecipientsPreserved", missingRecipients);
    }

    private static void equipment(List<Unstructured> sources, Map<String, Object> report) {
        JsonNode before = JSON.valueToTree(sources);
        int pending = 0;
        int nonModel = 0;
        int empty = 0;
        for (int i = 0; i < sources.size(); i++) {
            var result = V2EquipmentConversion.convert(sources.get(i), "sample-model-" + i);
            switch (result.disposition()) {
                case PROPOSAL -> {
                    pending++;
                    JsonNode raw = JSON.valueToTree(sources.get(i).getData());
                    var spec = result.model().getSpec();
                    require(spec.review() == EquipmentModel.Review.PENDING && !spec.deleted()
                        && spec.brand() == null && spec.linkedModelId() == null && spec.aliases().isEmpty()
                        && Objects.equals(rawText(raw, "/spec/value"), spec.originalName())
                        && Objects.equals(spec.originalName(), spec.model()), "MODEL_PROMOTED_OR_CHANGED");
                }
                case NON_MODEL_CATEGORY -> nonModel++;
                case EMPTY_ENTRY -> empty++;
            }
        }
        require(sources.size() == 51 && pending == 21 && nonModel == 24 && empty == 6, "EQUIPMENT_COUNTS_CHANGED");
        require(before.equals(JSON.valueToTree(sources)), "EQUIPMENT_SOURCE_CHANGED");
        report.put("equipmentSourceRows", sources.size());
        report.put("pendingModels", pending);
        report.put("nonModelRowsForReconciliation", nonModel);
        report.put("emptyRowsForReconciliation", empty);
    }

    private static void bureaus(List<Unstructured> sources, Map<String, Object> report) {
        JsonNode before = JSON.valueToTree(sources);
        int missingCountry = 0;
        for (int i = 0; i < sources.size(); i++) {
            JsonNode raw = JSON.valueToTree(sources.get(i).getData());
            var bureau = V2BureauConversion.convert(sources.get(i), "sample-bureau-" + i);
            var spec = bureau.getSpec();
            require(Objects.equals(spec.name(), rawText(raw, "/spec/bureauName"))
                && Objects.equals(spec.name(), spec.recipient())
                && Objects.equals(spec.addressLine2(), rawText(raw, "/spec/address"))
                && spec.enabled() && !spec.deleted() && spec.verifiedAt() == null, "BUREAU_FIELDS_CHANGED");
            String sourceCountry = rawText(raw, "/spec/destinationCountry");
            if (sourceCountry == null || sourceCountry.isBlank()) {
                missingCountry++;
                require(spec.country() == null, "BUREAU_COUNTRY_INVENTED");
            } else { require(sourceCountry.equals(spec.country()), "BUREAU_COUNTRY_CHANGED"); }
        }
        require(sources.size() == 4 && missingCountry == 1, "BUREAU_COUNTS_CHANGED");
        require(before.equals(JSON.valueToTree(sources)), "BUREAU_SOURCE_CHANGED");
        report.put("bureaus", sources.size());
        report.put("unknownBureauCountriesPreserved", missingCountry);
    }

    private static void stationEquipment(List<Unstructured> sources, Map<String, Object> report) {
        JsonNode before = JSON.valueToTree(sources);
        var result = V2StationEquipmentConversion.convert(sources);
        require(sources.size() == 5 && result.reconciliation().size() == 5, "STATION_EQUIPMENT_COUNTS_CHANGED");
        int convertedPower = 0;
        int retainedPower = 0;
        for (int i = 0; i < sources.size(); i++) {
            JsonNode raw = JSON.valueToTree(sources.get(i).getData());
            var review = result.reconciliation().get(i);
            require(Objects.equals(review.rigName(), rawText(raw, "/spec/rigName"))
                && JSON.valueToTree(review.antennas()).equals(raw.at("/spec/antennas"))
                && JSON.valueToTree(review.modes()).equals(raw.at("/spec/modes")), "STATION_COMBINATION_CHANGED");
            for (int j = 0; j < review.powers().size(); j++) {
                var power = review.powers().get(j);
                require(Objects.equals(power.original(), raw.at("/spec/powers/" + j).textValue()), "STATION_POWER_ORIGINAL_CHANGED");
                if (power.disposition() == V2StationEquipmentConversion.PowerDisposition.WATTS) { convertedPower++; }
                else if (power.disposition() == V2StationEquipmentConversion.PowerDisposition.UNCONVERTED) { retainedPower++; }
            }
        }
        require(convertedPower == 4 && retainedPower == 6, "STATION_POWER_COUNTS_CHANGED");
        require(result.candidates().feedlines().isEmpty() && result.candidates().cities().isEmpty()
            && result.candidates().gridsquares().isEmpty(), "STATION_CANDIDATES_INVENTED");
        require(before.equals(JSON.valueToTree(sources)), "STATION_EQUIPMENT_SOURCE_CHANGED");
        report.put("stationCombinationsPreserved", sources.size());
        report.put("stationRigCandidates", result.candidates().rigs().size());
        report.put("stationAntennaCandidates", result.candidates().antennas().size());
        report.put("stationPowerCandidates", result.candidates().powers().size());
        report.put("stationWattValuesConverted", convertedPower);
        report.put("stationPowerTextPreserved", retainedPower);
    }

    private static String rawText(JsonNode raw, String path) {
        var value = raw.at(path);
        return value.isMissingNode() || value.isNull() ? null : value.textValue();
    }

    private static void migrationPreview(List<Unstructured> sources, String browserZone, String serverZone,
                                         Map<String, Object> report) {
        var frozen = V2SourceSnapshot.capture(sources);
        var restored = frozen.sources().stream().map(V2SourceSnapshot.Source::read).toList();
        V2SourceSnapshot.requireUnchanged(frozen, restored);
        // User confirmed this production source on 2026-11-13; do not read the test machine's zone.
        require("Asia/Shanghai".equals(serverZone), "CONFIRMED_SOURCE_SERVER_ZONE_REQUIRED");
        var preview = V2MigrationPreview.plan(restored, browserZone, serverZone);
        require(preview.issues().isEmpty(), "UNEXPECTED_MIGRATION_PREVIEW_ISSUE");
        int reviews = 0;
        for (var application : preview.applications()) {
            var time = application.reviewedTime();
            if (time.raw() == null || time.raw().isBlank()) { continue; }
            var expected = java.time.LocalDateTime.parse(time.raw().replace(' ', 'T'))
                .toInstant(java.time.ZoneOffset.ofHours(8));
            require(expected.equals(time.instant()) && time.problem() == null, "SERVER_REVIEW_UTC_OFFSET_CHANGED");
            reviews++;
        }
        require(reviews == 43, "SERVER_REVIEW_COUNTS_CHANGED");
        require(preview.counts().physicalCards() == 374 && preview.counts().ignoredCardRecords() == 81
            && preview.counts().nonPhysicalCardRecords() == 14, "PREVIEW_PHYSICAL_COUNTS_CHANGED");
        require(preview.numbering().allocatedThrough() == 282 && preview.numbering().nextSequence() == 283,
            "PREVIEW_RECEIVED_COUNTER_CHANGED");
        require(preview.designRows().size() == 8 && preview.designRows().stream()
            .allMatch(row -> row.stock() != null && row.stock().problem() == null), "PREVIEW_STOCK_INVALID");
        var adjusted = preview.designRows().stream()
            .filter(row -> row.stock().basis() == V2StockReconciliation.Basis.RAISED_TO_OCCUPIED).toList();
        require(adjusted.size() == 2 && adjusted.stream().allMatch(row -> row.stock().availableCards() == 0
            && row.stock().blankCards() == 0 && row.stock().targetTotal().equals(row.occupiedCards())
            && row.stock().sourceBase().equals(row.sourceBase())), "PREVIEW_STOCK_ADJUSTMENT_CHANGED");
        require(preview.receivedLinks().stream().filter(row -> row.candidates().size() > 1).count() == 30,
            "PREVIEW_SPLIT_RELATIONS_CHANGED");
        require(preview.receivedLinks().stream().filter(row -> row.initialChoice() != null).count() == 178,
            "PREVIEW_UNIQUE_RELATIONS_CHANGED");
        report.put("sourceSnapshotObjects", frozen.sources().size());
        report.put("sourceSnapshotSha256", frozen.sha256());
        report.put("previewPhysicalCards", preview.counts().physicalCards());
        report.put("previewIgnoredUnmadeCards", preview.counts().ignoredCardRecords());
        report.put("previewPendingPhysicalStockCounts", 0);
        report.put("previewApprovedStockAdjustments", adjusted.size());
        report.put("previewPendingSplitRelations", 30);
        report.put("previewUniqueRelations", 178);
        report.put("previewPendingServerZoneRows", preview.issues().size());
        report.put("productionServerZoneConfirmed", true);
        report.put("productionServerTimeZone", serverZone);
        report.put("serverReviewTimesConverted", reviews);
        report.put("targetGraphPersisted", false);
    }

    private static void stationProfile(List<Unstructured> sources, Map<String, Object> report) {
        require(sources.size() == 1, "STATION_PROFILE_COUNT_CHANGED");
        JsonNode before = JSON.valueToTree(sources);
        JsonNode raw = JSON.valueToTree(sources.getFirst().getData());
        var result = V2StationProfileConversion.convert(sources.getFirst());
        var profile = result.profile();
        require(Objects.equals(profile.recipient(), stationText(raw, "/spec/myName"))
            && Objects.equals(profile.addressLine2(), stationText(raw, "/spec/myAddress"))
            && Objects.equals(profile.recipientEn(), stationText(raw, "/spec/myNameEn"))
            && Objects.equals(profile.addressLine2En(), stationText(raw, "/spec/myAddressEn")), "STATION_LANGUAGE_FIELDS_CHANGED");
        require(Objects.equals(profile.postalCode(), stationText(raw, "/spec/myPostalCode"))
            && Objects.equals(profile.phone(), stationText(raw, "/spec/myTelephone"))
            && Objects.equals(profile.email(), stationText(raw, "/spec/myEmail"))
            && Objects.equals(profile.postalCodeEn(), profile.postalCode())
            && Objects.equals(profile.phoneEn(), profile.phone())
            && Objects.equals(profile.emailEn(), profile.email()), "STATION_SHARED_FIELDS_NOT_SEEDED_TO_BOTH_GROUPS");
        require(profile.grid() == null && profile.country() == null && profile.countryEn() == null,
            "STATION_UNKNOWN_FIELDS_INVENTED");
        require(Objects.equals(result.sourceCallsign(), stationText(raw, "/spec/myCallSign"))
            && Objects.equals(result.remarks(), stationText(raw, "/spec/stationRemarks")), "STATION_RECONCILIATION_CHANGED");
        require(before.equals(JSON.valueToTree(sources)), "STATION_PROFILE_SOURCE_CHANGED");
        report.put("stationProfiles", sources.size());
        report.put("independentReceivingGroups", 2);
        report.put("sharedContactFieldsSeededToBothGroups", 3);
    }

    private static String stationText(JsonNode raw, String path) {
        String value = rawText(raw, path);
        return value == null || value.isBlank() ? null : value;
    }

    /** Test-only no-link choices exercise the rest of the graph, never approve the 30 real decisions. */
    private static void diagnosticTargetGraph(JsonNode fixture, Map<String, Object> report) {
        var source = sources(fixture, "nativeSources");
        var original = V2SourceSnapshot.capture(source);
        String browser = fixture.path("browserTimeZone").asText();
        String server = fixture.path("serverTimeZone").asText();
        var preview = V2MigrationPreview.plan(source, browser, server);
        var designs = new LinkedHashMap<String, V2MigrationTargets.DesignChoice>();
        var images = new LinkedHashMap<String, com.bi1kbu.qsl.card.CardImage>();
        var attachments = new LinkedHashMap<String, JsonNode>();
        for (var attachment : fixture.path("attachments")) {
            attachments.put(attachment.at("/metadata/name").asText(), attachment);
        }
        for (var row : preview.designRows()) {
            designs.put(row.sourceId(), new V2MigrationTargets.DesignChoice(row.usages(), null, row.sortOrder()));
            var raw = source.stream().filter(value -> value.getKind().equals("StationCard")
                && value.getMetadata().getName().equals(row.sourceId())).findFirst().orElseThrow();
            String imageName = JSON.valueToTree(raw.getData()).at("/spec/imageAttachmentName").asText();
            var image = attachments.get(imageName);
            require(image != null, "GRAPH_IMAGE_MISSING");
            images.put(row.sourceId(), new com.bi1kbu.qsl.card.CardImage(imageName,
                java.net.URI.create(image.at("/status/permalink").asText()).getRawPath()));
        }
        var now = java.time.Instant.parse("2026-11-13T00:00:00Z");
        var choices = new V2MigrationTargets.Choices("offline-diagnostic-only", "BG0TEST", "diagnostic-owner", now,
            now, null, designs, Map.of(), true);
        boolean blocked = false;
        try { V2MigrationTargets.assemble(source, browser, server, choices, images); }
        catch (org.springframework.web.server.ResponseStatusException error) {
            blocked = error.getReason() != null && error.getReason().contains("关联尚未核对");
        }
        require(blocked, "UNREVIEWED_REAL_RELATIONS_MUST_BLOCK");

        var testOnlyLinks = new LinkedHashMap<String, V2ReceivedLinkPlanning.Choice>();
        for (var row : preview.receivedLinks()) {
            if (row.candidates().size() > 1) {
                testOnlyLinks.put(row.sourceReceivedId(), new V2ReceivedLinkPlanning.Choice(null));
            }
        }
        require(testOnlyLinks.size() == 30, "GRAPH_PENDING_RELATIONS_CHANGED");
        choices = new V2MigrationTargets.Choices("offline-diagnostic-only", "BG0TEST", "diagnostic-owner", now,
            now, null, designs, testOnlyLinks, true);
        var graph = V2MigrationTargets.assemble(source, browser, server, choices, images);
        var counts = new LinkedHashMap<String, Long>();
        for (var record : graph.records()) { counts.merge(record.getKind(), 1L, Long::sum); }
        require(counts.equals(Map.ofEntries(Map.entry("CallsignInstance", 1L), Map.entry("Activity", 1L),
            Map.entry("SharedProfile", 200L), Map.entry("Bureau", 4L), Map.entry("EquipmentModel", 21L),
            Map.entry("CardDesign", 8L), Map.entry("CardDesignOrder", 1L), Map.entry("Qso", 315L),
            Map.entry("Card", 374L), Map.entry("ReceivedItem", 280L), Map.entry("CardApplication", 43L))),
            "DIAGNOSTIC_TARGET_COUNTS_CHANGED");
        for (var record : graph.records()) {
            if (record instanceof com.bi1kbu.qsl.card.CardDesign design) {
                long used = graph.records().stream().filter(value -> value instanceof com.bi1kbu.qsl.card.Card card
                    && card.getSpec().cardDesignId().equals(design.getMetadata().getName())).count();
                var row = preview.designRows().stream().filter(value -> value.cardVersion().equals(design.getSpec().name()))
                    .findFirst().orElseThrow();
                require(used == row.occupiedCards() && design.getSpec().totalQuantity() == row.stock().targetTotal(),
                    "GRAPH_STOCK_DOES_NOT_MATCH_PHYSICAL_CARDS");
            }
        }
        V2SourceSnapshot.requireUnchanged(original, source);
        verifyTargetPersistenceFormat(graph, report);
        report.put("diagnosticTargetCounts", counts);
        report.put("diagnosticTargetGraphOnly", true);
        report.put("diagnosticSplitLinkTreatment", "30 explicit no-link choices for offline validation only; not user-approved");
        report.put("unreviewedActualRelationsBlockExecution", true);
        report.put("realSplitLinkDecisionsStillRequired", 30);
    }

    /** A test store checks all real target types without calling a Halo server or creating business records. */
    private static void verifyTargetPersistenceFormat(V2MigrationTargets.Plan graph, Map<String, Object> report) {
        var client = org.mockito.Mockito.mock(run.halo.app.extension.ReactiveExtensionClient.class);
        var rows = new LinkedHashMap<String, V2MigrationItem>();
        org.mockito.Mockito.when(client.fetch(org.mockito.ArgumentMatchers.eq(V2MigrationItem.class),
            org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> reactor.core.publisher.Mono
                .justOrEmpty(rows.get(call.<String>getArgument(1))));
        org.mockito.Mockito.when(client.create(org.mockito.ArgumentMatchers.any(V2MigrationItem.class)))
            .thenAnswer(call -> {
                V2MigrationItem input = call.getArgument(0);
                var mapper = run.halo.app.infra.utils.JsonUtils.mapper();
                var stored = mapper.readValue(mapper.writeValueAsString(input), V2MigrationItem.class);
                require(rows.putIfAbsent(stored.getMetadata().getName(), stored) == null, "DUPLICATE_TARGET_ITEM_WRITE");
                return reactor.core.publisher.Mono.just(stored);
            });
        org.mockito.Mockito.when(client.listAll(org.mockito.ArgumentMatchers.eq(V2MigrationItem.class),
            org.mockito.ArgumentMatchers.any(run.halo.app.extension.ListOptions.class),
            org.mockito.ArgumentMatchers.any(org.springframework.data.domain.Sort.class)))
            .thenAnswer(call -> reactor.core.publisher.Flux.fromIterable(List.copyOf(rows.values())));
        var writer = new V2MigrationWriter(client);
        var descriptor = writer.prepare("offline-diagnostic-only", graph);
        require(descriptor.count() == graph.records().size() && rows.size() == descriptor.count(),
            "TARGET_PERSISTENCE_COUNTS_CHANGED");
        var resumed = new V2MigrationWriter(client).prepare("offline-diagnostic-only", graph);
        require(descriptor.equals(resumed) && rows.size() == descriptor.count(), "TARGET_PREPARATION_NOT_REPEATABLE");
        report.put("diagnosticTargetItemsInTestStore", rows.size());
        report.put("realTargetExecutionAttempted", false);
    }

    private static List<Unstructured> sources(JsonNode fixture, String field) {
        require(fixture.path(field).isArray(), "FIXTURE_ARRAY_REQUIRED");
        var result = new ArrayList<Unstructured>();
        for (var value : fixture.path(field)) {
            result.add(new Unstructured(JSON.convertValue(value, new TypeReference<Map<String, Object>>() { })));
        }
        return result;
    }

    private static void require(boolean value, String code) { if (!value) { throw new Check(code); } }
    private static final class Check extends IllegalArgumentException {
        private final String code;
        private Check(String code) { super(code); this.code = code; }
    }
}
