package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import run.halo.app.extension.Unstructured;

/** Read-only review planning. A clean preview is not target-object, attachment or execution validation. */
public final class V2MigrationPreview {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LINK_SCOPE = "v2-source-station-preview";
    private static final Set<String> KINDS = V2SourceCatalog.entries().stream()
        .map(V2SourceCatalog.SourceType::kind).collect(java.util.stream.Collectors.toUnmodifiableSet());

    private V2MigrationPreview() { }

    public record Issue(String kind, String sourceId, Integer sourcePosition, String path, String code) { }
    /** Null classification totals mean source problems prevent an exact total, never zero successful records. */
    public record Counts(int sourceQsoRecords, int sourceCardRecords, Long physicalCards,
                         Long ignoredCardRecords, Long nonPhysicalCardRecords, boolean classificationComplete) { }
    /** previewKey identifies a proposed source split only; it is not a persisted Card ID. */
    public record PhysicalCard(String previewKey, String sourceCardId, String cardVersion, String sourceDesignId) { }
    public record CardRow(String sourceId, Card.Type type, V2CardSelection.Disposition disposition,
                          V2CardSelection.IgnoreReason ignoreReason, boolean made,
                          List<PhysicalCard> cards, V2EyeballTime.Plan time) {
        public CardRow { cards = List.copyOf(cards); }
    }
    /** Unknown occupancy or reservation totals disable reconciliation rather than understating consumption. */
    public record DesignRow(String sourceId, String cardVersion, Integer sortOrder, CardDesign.Usages usages,
                            Long sourceBase, Long occupiedCards, Long reservedCards, V2StockReconciliation.Result stock) { }
    public record ReceivedLink(String sourceReceivedId, List<PhysicalCard> candidates,
                               List<String> nonPhysicalReferences, V2ReceivedLinkPlanning.Choice initialChoice,
                               V2ReceivedLinkPlanning.PendingReason pendingReason, List<Issue> issues) {
        public ReceivedLink {
            candidates = List.copyOf(candidates);
            nonPhysicalReferences = List.copyOf(nonPhysicalReferences);
            issues = List.copyOf(issues);
        }
    }
    public record ApplicationRow(V2ApplicationDisposition.Entry disposition, V2ServerTime.Conversion reviewedTime) { }
    public record Preview(String browserTimeZone, String serverTimeZone, Map<String, Integer> sourceCounts,
                          List<V2StationProfileConversion.Result> stationProfiles,
                          V2StationEquipmentConversion.Result stationCandidates, Map<String, String> activityNames,
                          Counts counts, List<DesignRow> designRows, List<CardRow> cardRows,
                          List<PhysicalCard> physicalCards, V2ReceiptNumbering.Plan numbering,
                          List<ReceivedLink> receivedLinks, List<ApplicationRow> applications, List<Issue> issues) {
        public Preview {
            sourceCounts = Map.copyOf(sourceCounts);
            stationProfiles = List.copyOf(stationProfiles);
            activityNames = Map.copyOf(activityNames);
            designRows = List.copyOf(designRows);
            cardRows = List.copyOf(cardRows);
            physicalCards = List.copyOf(physicalCards);
            receivedLinks = List.copyOf(receivedLinks);
            applications = List.copyOf(applications);
            issues = List.copyOf(issues);
        }

        @JsonProperty("sourceQsoCallsign")
        public String sourceQsoCallsign() {
            return V2StationProfileConversion.mainCallsign(stationProfiles);
        }
    }

    public static Preview plan(List<Unstructured> snapshot, String browserTimeZone, String serverTimeZone) {
        if (snapshot == null) { throw new IllegalArgumentException("A complete frozen source snapshot is required"); }
        var issues = new ArrayList<Issue>();
        var sourceCounts = new LinkedHashMap<String, Integer>();
        KINDS.forEach(kind -> sourceCounts.put(kind, 0));
        var sources = index(snapshot, sourceCounts, issues);
        boolean identitiesComplete = issues.isEmpty();
        ZoneId serverZone = zone(serverTimeZone, "/serverTimeZone", false, issues);
        zone(browserTimeZone, "/browserTimeZone", true, issues);
        var stations = new ArrayList<V2StationProfileConversion.Result>();
        for (var source : sources(sources, "StationProfile")) {
            try { stations.add(V2StationProfileConversion.convert(source.value())); }
            catch (V2StationProfileConversion.InvalidConversion error) { issue(issues, source, error.path(), error.code()); }
        }
        V2StationEquipmentConversion.Result stationCandidates = null;
        try {
            stationCandidates = V2StationEquipmentConversion.convert(sources(sources, "StationEquipment")
                .stream().map(Source::value).toList());
        } catch (V2StationEquipmentConversion.InvalidConversion error) {
            issues.add(new Issue("StationEquipment", null, null, error.path(), error.code()));
        }
        var activityNames = new LinkedHashMap<String, String>();
        for (var source : sources(sources, "OfflineActivity")) {
            try {
                String name = text(source, "/spec/activityName");
                if (name != null) { activityNames.put(source.id().name(), name); }
            } catch (InvalidField error) { issue(issues, source, error.path, error.code); }
        }

        var designs = new ArrayList<DesignRow>();
        var byVersion = new LinkedHashMap<String, DesignRow>();
        var duplicateVersions = new HashSet<String>();
        for (var source : sources(sources, "StationCard")) {
            try {
                String version = text(source, "/spec/cardVersion");
                if (version == null || version.length() > 128 || version.strip().equals("不发卡")) {
                    throw field("/spec/cardVersion", "PHYSICAL_DESIGN_REQUIRED");
                }
                Long order = integer(source, "/spec/sortOrder");
                if (order != null && (order < Integer.MIN_VALUE || order > Integer.MAX_VALUE)) {
                    throw field("/spec/sortOrder", "INVALID_INTEGER");
                }
                var row = new DesignRow(source.id().name(), version, order == null ? null : order.intValue(),
                    V2CardDesignConversion.proposedUsages(source.value()), integer(source, "/spec/availableInventory"),
                    null, null, null);
                designs.add(row);
                if (byVersion.putIfAbsent(version.strip(), row) != null) {
                    duplicateVersions.add(version.strip());
                    issue(issues, source, "/spec/cardVersion", "DUPLICATE_DESIGN_VERSION");
                }
            } catch (InvalidField error) { issue(issues, source, error.path, error.code); }
            catch (V2CardDesignConversion.InvalidConversion error) { issue(issues, source, error.path(), error.code()); }
        }
        duplicateVersions.forEach(byVersion::remove);

        var cardRows = new ArrayList<CardRow>();
        var physical = new ArrayList<PhysicalCard>();
        var cardsBySource = new LinkedHashMap<String, CardRow>();
        boolean cardsComplete = identitiesComplete;
        for (var source : sources(sources, "CardRecord")) {
            try {
                var selection = V2CardSelection.inspect(source.value(), activityNames);
                var split = new ArrayList<PhysicalCard>();
                if (selection.disposition() == V2CardSelection.Disposition.PHYSICAL) {
                    var versions = V2ApplicationInspection.versions(text(source, "/spec/cardVersion"));
                    if (versions.isEmpty()) { throw field("/spec/cardVersion", "PHYSICAL_CARD_VERSION_REQUIRED"); }
                    if (selection.type() == Card.Type.QSL && versions.size() > 1) {
                        throw field("/spec/cardVersion", "MULTIPLE_QSL_DESIGNS_REQUIRE_REVIEW");
                    }
                    for (String version : versions) {
                        var design = byVersion.get(version);
                        if (design == null) { throw field("/spec/cardVersion", "CARD_DESIGN_UNRESOLVED"); }
                        split.add(new PhysicalCard("v2-preview-card-" + RequestIdentity.digest(source.id().name(), version),
                            source.id().name(), version, design.sourceId()));
                    }
                }
                V2EyeballTime.Plan time = null;
                if (selection.disposition() == V2CardSelection.Disposition.PHYSICAL && selection.type() != Card.Type.QSL) {
                    try {
                        time = V2EyeballTime.inspect(source.value(), browserTimeZone);
                        if (time.time().problem() != null) {
                            issue(issues, source, "/spec/cardDate,cardTime", time.time().problem().name());
                        }
                    } catch (IllegalArgumentException error) {
                        var known = java.util.regex.Pattern.compile(
                            "2\\.3\\.35 card time requires review: (/[A-Za-z/]+) \\(([A-Z_]+)\\)")
                            .matcher(error.getMessage() == null ? "" : error.getMessage());
                        if (!known.matches()) { throw error; }
                        issue(issues, source, known.group(1), known.group(2));
                    }
                }
                var row = new CardRow(source.id().name(), selection.type(), selection.disposition(), selection.ignoreReason(),
                    selection.lifecycle() != null && selection.lifecycle().made(), split, time);
                cardRows.add(row);
                cardsBySource.put(row.sourceId(), row);
                physical.addAll(split);
            } catch (InvalidField error) {
                cardsComplete = false;
                issue(issues, source, error.path, error.code);
            } catch (V2CardSelection.InvalidSelection error) {
                cardsComplete = false;
                issue(issues, source, error.path(), error.code());
            } catch (IllegalArgumentException error) {
                // Suppression's public adapter exposes fixed codes in this exception type.
                String prefix = "2.3.35 non-physical card requires review: ";
                if (error.getMessage() == null || !error.getMessage().startsWith(prefix)) { throw error; }
                cardsComplete = false;
                issue(issues, source, "/spec", error.getMessage().substring(prefix.length()));
            }
        }

        var inspection = V2ApplicationInspection.inspect(sources.values().stream().map(Source::value).toList());
        var applicationPlan = V2ApplicationDisposition.plan(inspection);
        var applications = new ArrayList<ApplicationRow>();
        var reserved = new LinkedHashMap<String, Long>();
        boolean reservationsComplete = identitiesComplete && applicationPlan.sourceIssues().isEmpty();
        for (var problem : applicationPlan.sourceIssues()) {
            issues.add(new Issue(problem.source().kind(), problem.source().name(), null, problem.path(), problem.code().name()));
        }
        var reviewBySource = new LinkedHashMap<V2SourceReader.SourceName, V2ApplicationInspection.Review>();
        inspection.applications().forEach(value -> reviewBySource.put(value.source(), value.review()));
        for (var entry : applicationPlan.entries()) {
            for (var problem : entry.problems()) {
                reservationsComplete = false;
                issues.add(new Issue(entry.source().kind(), entry.source().name(), null, problem.path(), problem.code()));
            }
            var reviewTime = V2ServerTime.convert(reviewBySource.get(entry.source()).reviewedAt(), serverZone);
            if (reviewTime.problem() != null) {
                issues.add(new Issue(entry.source().kind(), entry.source().name(), null, "/status/reviewedAt", reviewTime.problem().name()));
            }
            applications.add(new ApplicationRow(entry, reviewTime));
            if (!entry.problems().isEmpty()) { continue; }
            for (var item : entry.uncreatedItems()) {
                var design = byVersion.get(item.cardVersion());
                if (design == null) {
                    reservationsComplete = false;
                    issues.add(new Issue(entry.source().kind(), entry.source().name(), null, "/spec/cardVersion", "RESERVED_DESIGN_UNRESOLVED"));
                } else {
                    reserved.merge(design.sourceId(), 1L, Math::addExact);
                }
            }
        }
        var occupied = new LinkedHashMap<String, Long>();
        physical.forEach(card -> occupied.merge(card.sourceDesignId(), 1L, Math::addExact));
        var reconciled = new ArrayList<DesignRow>();
        for (var row : designs) {
            Long used = cardsComplete ? occupied.getOrDefault(row.sourceId(), 0L) : null;
            Long held = reservationsComplete ? reserved.getOrDefault(row.sourceId(), 0L) : null;
            var stock = used == null || held == null ? null : V2StockReconciliation.reconcile(row.sourceBase(), used, held, null);
            reconciled.add(new DesignRow(row.sourceId(), row.cardVersion(), row.sortOrder(), row.usages(), row.sourceBase(), used, held, stock));
        }
        reconciled.sort(Comparator.comparing(DesignRow::sortOrder, Comparator.nullsLast(Integer::compareTo))
            .thenComparing(DesignRow::cardVersion).thenComparing(DesignRow::sourceId));

        var receivedSources = sources(sources, "ReceiveRecord");
        var numbering = numbering(sources, receivedSources, identitiesComplete, issues);
        var links = links(receivedSources, cardsBySource, issues);
        var counts = new Counts(sourceCounts.get("QsoRecord"), sourceCounts.get("CardRecord"),
            cardsComplete ? (long) physical.size() : null,
            cardsComplete ? cardRows.stream().filter(row -> row.disposition() == V2CardSelection.Disposition.IGNORED).count() : null,
            cardsComplete ? cardRows.stream().filter(row -> row.disposition() == V2CardSelection.Disposition.NON_PHYSICAL).count() : null,
            cardsComplete);
        return new Preview(browserTimeZone, serverTimeZone, sourceCounts, stations, stationCandidates, activityNames,
            counts, reconciled, cardRows, physical, numbering, links, applications, issues);
    }

    private static List<ReceivedLink> links(List<Source> received, Map<String, CardRow> cards, List<Issue> allIssues) {
        var result = new ArrayList<ReceivedLink>();
        for (var source : received) {
            var rowIssues = new ArrayList<Issue>();
            var candidates = new ArrayList<PhysicalCard>();
            var nonPhysical = new ArrayList<String>();
            try {
                String references = text(source, "/spec/outboundCardNames");
                var unique = new LinkedHashSet<String>();
                if (references != null) {
                    // The old receive editor and service store comma-separated resource names.
                    for (String value : references.split(",", -1)) { if (!value.isBlank()) { unique.add(value.strip()); } }
                }
                for (String id : unique) {
                    var card = cards.get(id);
                    if (card == null) { issue(rowIssues, source, "/spec/outboundCardNames", "CARD_REFERENCE_UNRESOLVED"); }
                    else if (card.disposition() == V2CardSelection.Disposition.NON_PHYSICAL) { nonPhysical.add(id); }
                    else if (card.disposition() == V2CardSelection.Disposition.IGNORED) {
                        issue(rowIssues, source, "/spec/outboundCardNames", "IGNORED_CARD_HAS_RECEIVED_REFERENCE");
                    } else { candidates.addAll(card.cards()); }
                }
            } catch (InvalidField error) { issue(rowIssues, source, error.path, error.code); }
            V2ReceivedLinkPlanning.Result initialized = null;
            if (rowIssues.isEmpty()) {
                var row = new V2ReceivedLinkPlanning.Row(source.id().name(), LINK_SCOPE, candidates.stream()
                    .map(card -> new V2ReceivedLinkPlanning.Candidate(LINK_SCOPE, card.previewKey(), card.sourceDesignId())).toList(), null);
                initialized = V2ReceivedLinkPlanning.initialize(LINK_SCOPE, List.of(row)).getFirst();
                for (var problem : initialized.problems()) { issue(rowIssues, source, "/spec/outboundCardNames", problem.code().name()); }
            }
            result.add(new ReceivedLink(source.id().name(), candidates, nonPhysical,
                rowIssues.isEmpty() && initialized != null ? initialized.selection() : null,
                initialized == null ? null : initialized.pendingReason(), rowIssues));
            allIssues.addAll(rowIssues);
        }
        return result;
    }

    private static V2ReceiptNumbering.Plan numbering(Map<V2SourceReader.SourceName, Source> sources,
        List<Source> received, boolean identitiesComplete, List<Issue> issues) {
        var settings = sources(sources, "SystemSetting");
        if (!identitiesComplete) { return null; }
        if (settings.size() > 1) {
            issues.add(new Issue("SystemSetting", null, null, "/spec/receiveRecordSequence", "MULTIPLE_COUNTER_SOURCES"));
            return null;
        }
        Long counter = null;
        if (!settings.isEmpty()) {
            try { counter = integer(settings.getFirst(), "/spec/receiveRecordSequence"); }
            catch (InvalidField error) { issue(issues, settings.getFirst(), error.path, error.code); return null; }
        }
        try { return V2ReceiptNumbering.plan(received.stream().map(source -> source.id().name()).toList(), counter); }
        catch (V2ReceiptNumbering.InvalidNumbering error) {
            for (var problem : error.problems()) {
                if (problem.sourcePosition() == null) {
                    issues.add(new Issue("SystemSetting", settings.isEmpty() ? null : settings.getFirst().id().name(),
                        null, "/spec/receiveRecordSequence", problem.code().name()));
                } else {
                    issue(issues, received.get(problem.sourcePosition() - 1), "/metadata/name", problem.code().name());
                }
            }
            return null;
        }
    }

    private record Source(V2SourceReader.SourceName id, int position, Unstructured value, JsonNode raw) { }

    private static Map<V2SourceReader.SourceName, Source> index(List<Unstructured> snapshot,
        Map<String, Integer> counts, List<Issue> issues) {
        var result = new LinkedHashMap<V2SourceReader.SourceName, Source>();
        var duplicates = new HashSet<V2SourceReader.SourceName>();
        for (int index = 0; index < snapshot.size(); index++) {
            var value = snapshot.get(index);
            JsonNode raw = JSON.valueToTree(value == null ? null : value.getData());
            String kind = raw.path("kind").isTextual() ? raw.path("kind").textValue() : null;
            String name = raw.path("metadata").path("name").isTextual() ? raw.path("metadata").path("name").textValue() : null;
            if (kind != null && KINDS.contains(kind)) { counts.merge(kind, 1, Integer::sum); }
            if (kind == null || !KINDS.contains(kind) || name == null || name.isBlank()
                || name.length() > 253 || !name.equals(name.strip())
                || !(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(raw.path("apiVersion").asText())) {
                issues.add(new Issue(kind, name, index + 1, "/metadata", "SOURCE_IDENTITY_MISMATCH"));
                continue;
            }
            var id = new V2SourceReader.SourceName(kind, name);
            var source = new Source(id, index + 1, value, raw);
            if (result.putIfAbsent(id, source) != null) {
                duplicates.add(id);
                issue(issues, source, "/metadata/name", "DUPLICATE_SOURCE_IDENTITY");
            }
        }
        duplicates.forEach(result::remove);
        return result;
    }

    private static List<Source> sources(Map<V2SourceReader.SourceName, Source> all, String kind) {
        return all.values().stream().filter(source -> source.id().kind().equals(kind)).toList();
    }
    private static ZoneId zone(String value, String path, boolean required, List<Issue> issues) {
        if (!required && (value == null || value.isBlank())) { return null; }
        try { return ZoneId.of(value == null ? "" : value); }
        catch (DateTimeException error) { issues.add(new Issue(null, null, null, path, "INVALID_TIME_ZONE")); return null; }
    }
    private static void issue(List<Issue> issues, Source source, String path, String code) {
        issues.add(new Issue(source.id().kind(), source.id().name(), source.position(), path, code));
    }
    private static String text(Source source, String path) {
        var value = source.raw().at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw field(path, "INVALID_FIELD_TYPE"); }
        return value.textValue().isBlank() ? null : value.textValue();
    }
    private static Long integer(Source source, String path) {
        var value = source.raw().at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isIntegralNumber() || !value.canConvertToLong()) { throw field(path, "INVALID_INTEGER"); }
        return value.longValue();
    }
    private static InvalidField field(String path, String code) { return new InvalidField(path, code); }
    private static final class InvalidField extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidField(String path, String code) { super(code); this.path = path; this.code = code; }
    }
}
