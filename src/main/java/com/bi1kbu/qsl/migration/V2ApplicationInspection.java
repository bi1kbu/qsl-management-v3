package com.bi1kbu.qsl.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import run.halo.app.extension.Unstructured;

/** Read-only association evidence, not a conversion plan or permission to create cards. */
public final class V2ApplicationInspection {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HISTORY_CREATED = "历史已创建卡片";
    private static final Set<String> KINDS = Set.of("ExchangeRequest", "QslCardRequest", "CardRecord");

    private V2ApplicationInspection() { }

    /** The caller supplies one complete, consistent source snapshot from V2SourceReader. */
    public static Report inspect(List<Unstructured> snapshot) {
        var issues = new ArrayList<Issue>();
        var sources = new LinkedHashMap<V2SourceReader.SourceName, Source>();
        var duplicates = new HashSet<V2SourceReader.SourceName>();
        for (var value : snapshot) {
            JsonNode data = JSON.valueToTree(value.getData());
            var kind = data.path("kind").asText();
            if (!KINDS.contains(kind)) {
                continue;
            }
            var name = data.path("metadata").path("name");
            var id = new V2SourceReader.SourceName(kind, name.isTextual() ? name.textValue() : null);
            if (!name.isTextual() || name.textValue().isBlank()
                || !(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION)
                    .equals(data.path("apiVersion").asText())) {
                issues.add(new Issue(id, Code.INVALID_SOURCE_IDENTITY, "/metadata/name", null));
                continue;
            }
            if (sources.putIfAbsent(id, new Source(id, data, issues)) != null) {
                duplicates.add(id);
                issues.add(new Issue(id, Code.DUPLICATE_SOURCE, "/metadata/name", null));
            }
        }
        duplicates.forEach(sources::remove);
        var cards = new LinkedHashMap<String, Card>();
        sources.values().stream().filter(source -> source.id.kind().equals("CardRecord"))
            .forEach(source -> cards.put(source.id.name(), new Card(source.id.name(),
                source.text("/spec/callSign"), source.text("/spec/cardType"),
                source.text("/spec/sceneType"), source.text("/spec/cardVersion"),
                source.text("/spec/qsoRecordName"))));
        var applications = new ArrayList<Application>();
        for (var source : sources.values()) {
            if (source.id.kind().equals("ExchangeRequest")) {
                applications.add(inspectExchange(source, cards));
            } else if (source.id.kind().equals("QslCardRequest")) {
                applications.add(inspectQsl(source, cards));
            }
        }
        return resolveCompetingClaims(applications, issues);
    }

    private static Application inspectExchange(Source source, Map<String, Card> cards) {
        var review = review(source, Set.of("待审核", "已通过", "已拒绝"));
        var callSign = source.text("/spec/callSign");
        var versions = source.text("/spec/cardVersion");
        validateSelection(source, callSign, versions, "/spec/cardVersion");
        var scene = source.text("/spec/sceneType");
        // The 2.3.35 importer defaulted ExchangeRequest to QSO; its console still created online eyeball cards.
        // Accept that historical request marker without changing the source or the actual Card scene checks.
        if (!"ONLINE_EYEBALL".equals(scene) && !"QSO".equals(scene)) {
            source.issue(Code.APPLICATION_SCENE_MISMATCH, "/spec/sceneType", null);
        }
        var created = source.bool("/status/cardCreated");
        var reference = source.text("/status/createdCardRecordName");
        var association = association(source, cards, callSign, versions, null, reference, null,
            "/status/createdCardRecordName");
        if (Boolean.TRUE.equals(created) && blank(reference)) {
            source.issue(Code.CARD_CREATED_WITHOUT_LINK, "/status/cardCreated", null);
        }
        if (Boolean.FALSE.equals(created) && association.state() == LinkState.EXPLICIT_MATCH) {
            source.issue(Code.CARD_CREATION_FLAG_CONTRADICTION, "/status/cardCreated", reference);
            association = association.withState(LinkState.CONFLICT);
        }
        if (!"已通过".equals(review.status()) && (Boolean.TRUE.equals(created) || !blank(reference))) {
            source.issue(Code.REVIEW_CREATION_CONTRADICTION, "/status/reviewStatus", reference);
        }
        if ("已通过".equals(review.status()) && blank(reference)) {
            source.issue(Code.APPROVED_LINK_UNRESOLVED, "/status/createdCardRecordName", null);
        }
        return new Application(source.id, review, created, null, List.of(association));
    }

    private static Application inspectQsl(Source source, Map<String, Card> cards) {
        var review = review(source, Set.of("待处理", "通过", "拒绝"));
        var callSign = source.text("/spec/callSign");
        var creation = source.text("/status/cardCreationStatus");
        if (!Set.of("未创建", "创建中", "全部成功", "部分失败").contains(orEmpty(creation))) {
            source.issue(Code.UNKNOWN_CARD_CREATION_STATUS, "/status/cardCreationStatus", null);
        }
        var items = source.array("/spec/qsoItems");
        if (items.isEmpty()) {
            source.issue(Code.QSL_ITEMS_MISSING, "/spec/qsoItems", null);
        }
        var requested = new LinkedHashMap<String, String>();
        for (int i = 0; i < items.size(); i++) {
            var path = "/spec/qsoItems/" + i;
            var qso = source.text(path + "/qsoRecordName");
            var versions = source.text(path + "/cardVersion");
            validateSelection(source, callSign, versions, path + "/cardVersion");
            if (blank(qso) || versions(versions).size() != 1) {
                source.issue(Code.QSL_ITEM_INVALID, path, null);
            }
            if (requested.putIfAbsent(orEmpty(qso), versions) != null) {
                source.issue(Code.DUPLICATE_QSO_ITEM, path, null);
            }
        }
        var results = source.array("/status/createdCards");
        var resultQsos = new HashSet<String>();
        var associations = new ArrayList<Association>();
        int successful = 0;
        for (int i = 0; i < results.size(); i++) {
            var path = "/status/createdCards/" + i;
            var qso = source.text(path + "/qsoRecordName");
            var versions = source.text(path + "/cardVersion");
            var reference = source.text(path + "/cardRecordName");
            var result = source.text(path + "/creationStatus");
            boolean matchesItem = requested.containsKey(orEmpty(qso))
                && !blank(qso) && sameVersions(requested.get(qso), versions);
            if (!matchesItem) {
                source.issue(Code.QSL_RESULT_ITEM_MISMATCH, path, reference);
            }
            if (!resultQsos.add(orEmpty(qso))) {
                source.issue(Code.DUPLICATE_QSO_RESULT, path, reference);
            }
            if (!Set.of("成功", "失败").contains(orEmpty(result))) {
                source.issue(Code.UNKNOWN_ITEM_CREATION_STATUS, path + "/creationStatus", reference);
            }
            var link = association(source, cards, callSign, versions, qso, reference, result,
                path + "/cardRecordName");
            if (!matchesItem && link.state() == LinkState.EXPLICIT_MATCH) {
                link = link.withState(LinkState.CONFLICT);
            }
            if ("成功".equals(result)) {
                successful++;
                if (blank(reference)) {
                    source.issue(Code.QSL_SUCCESS_WITHOUT_CARD, path, null);
                }
            } else {
                source.issue(Code.QSL_RESULT_UNRESOLVED, path, reference);
                if (!blank(reference)) {
                    source.issue(Code.QSL_RESULT_CARD_CONTRADICTION, path, reference);
                    link = link.withState(LinkState.CONFLICT);
                }
            }
            associations.add(link);
        }
        for (var item : requested.entrySet()) {
            if (!resultQsos.contains(item.getKey())) {
                associations.add(association(source, cards, callSign, item.getValue(), item.getKey(),
                    null, null, "/status/createdCards"));
                if ("通过".equals(review.status())) {
                    source.issue(Code.APPROVED_LINK_UNRESOLVED, "/status/createdCards", null);
                }
            }
        }
        if (("全部成功".equals(creation) && (items.isEmpty() || successful != items.size()
            || results.size() != items.size() || resultQsos.size() != requested.size()))
            || ("未创建".equals(creation) && !results.isEmpty())) {
            source.issue(Code.CARD_CREATION_SUMMARY_CONTRADICTION, "/status/cardCreationStatus", null);
        }
        if (!"通过".equals(review.status()) && (!results.isEmpty() || !"未创建".equals(creation))) {
            source.issue(Code.REVIEW_CREATION_CONTRADICTION, "/status/reviewStatus", null);
        }
        return new Application(source.id, review, null, creation, List.copyOf(associations));
    }

    private static Review review(Source source, Set<String> known) {
        var status = source.text("/status/reviewStatus");
        if (!known.contains(orEmpty(status))) {
            source.issue(Code.UNKNOWN_REVIEW_STATUS, "/status/reviewStatus", null);
        }
        return new Review(status, source.text("/status/reviewReason"), source.text("/status/reviewedBy"),
            source.text("/status/reviewedAt"));
    }

    private static void validateSelection(Source source, String callSign, String versions, String path) {
        if (blank(callSign)) {
            source.issue(Code.APPLICATION_CALLSIGN_MISSING, "/spec/callSign", null);
        }
        if (versions(versions).isEmpty()) {
            source.issue(Code.CARD_SELECTION_MISSING, path, null);
        }
    }

    private static Association association(Source source, Map<String, Card> cards, String callSign,
        String versions, String qso, String reference, String result, String path) {
        boolean qsl = source.id.kind().equals("QslCardRequest");
        var candidates = cards.values().stream()
            .filter(card -> card.matches(callSign, versions, qso, qsl))
            .map(Card::name).sorted().toList();
        LinkState state;
        if (blank(reference)) {
            state = LinkState.NO_EXPLICIT_LINK;
        } else if (HISTORY_CREATED.equals(reference)) {
            state = LinkState.HISTORY_CREATED_PLACEHOLDER;
            source.issue(Code.HISTORY_LINK_REQUIRES_REVIEW, path, null);
        } else if (!cards.containsKey(reference)) {
            state = LinkState.MISSING_CARD;
            source.issue(Code.CARD_REFERENCE_MISSING, path, reference);
        } else if (!cards.get(reference).matches(callSign, versions, qso, qsl)) {
            state = LinkState.CONFLICT;
            source.issue(Code.CARD_LINK_MISMATCH, path, reference);
        } else {
            state = LinkState.EXPLICIT_MATCH;
        }
        return new Association(qso, versions, reference, result, state, candidates);
    }

    private static Report resolveCompetingClaims(List<Application> applications, List<Issue> issues) {
        var claims = new HashMap<String, Set<V2SourceReader.SourceName>>();
        for (var application : applications) {
            for (var link : application.associations()) {
                if (!blank(link.declaredCardName()) && !HISTORY_CREATED.equals(link.declaredCardName())) {
                    claims.computeIfAbsent(link.declaredCardName(), ignored -> new HashSet<>())
                        .add(application.source());
                }
            }
        }
        var checked = new ArrayList<Application>();
        for (var application : applications) {
            var links = new ArrayList<Association>();
            for (var link : application.associations()) {
                if (claims.getOrDefault(link.declaredCardName(), Set.of()).size() > 1) {
                    issues.add(new Issue(application.source(), Code.CARD_LINK_COMPETITION,
                        "/status", link.declaredCardName()));
                    links.add(link.withState(LinkState.CONFLICT));
                } else {
                    links.add(link);
                }
            }
            checked.add(new Application(application.source(), application.review(),
                application.cardCreated(), application.cardCreationStatus(), List.copyOf(links)));
        }
        return new Report(List.copyOf(checked), List.copyOf(issues));
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static String orEmpty(String value) { return value == null ? "" : value; }
    private static String normalizedCallSign(String value) {
        return orEmpty(value).trim().toUpperCase(Locale.ROOT);
    }

    // Persisted card selections follow the old console's case-sensitive split/deduplication.
    // Public submission's case-insensitive lookup selected a StationCard, then stored its original spelling.
    static Set<String> versions(String value) {
        var result = new LinkedHashSet<String>();
        for (var part : orEmpty(value).split("[,，、;；]")) {
            if (!part.isBlank()) {
                result.add(part.trim());
            }
        }
        return result;
    }

    private static boolean sameVersions(String first, String second) {
        return !versions(first).isEmpty() && versions(first).equals(versions(second));
    }

    private record Card(String name, String callSign, String type, String scene, String versions, String qso) {
        boolean matches(String requestedCallSign, String requestedVersions, String requestedQso, boolean qsl) {
            return !blank(callSign) && normalizedCallSign(callSign).equals(normalizedCallSign(requestedCallSign))
                && (qsl ? "QSO".equals(type) && "QSO".equals(scene) && !blank(requestedQso)
                    && requestedQso.equals(qso) : "EYEBALL".equals(type) && "ONLINE_EYEBALL".equals(scene))
                && sameVersions(versions, requestedVersions);
        }
    }

    private record Source(V2SourceReader.SourceName id, JsonNode data, List<Issue> issues) {
        String text(String path) {
            var value = data.at(path);
            if (value.isMissingNode() || value.isNull()) {
                return null;
            }
            if (!value.isTextual()) {
                issue(Code.INVALID_FIELD_TYPE, path, null);
                return null;
            }
            return value.textValue();
        }

        Boolean bool(String path) {
            var value = data.at(path);
            if (value.isMissingNode() || value.isNull()) {
                return null;
            }
            if (!value.isBoolean()) {
                issue(Code.INVALID_FIELD_TYPE, path, null);
                return null;
            }
            return value.booleanValue();
        }

        List<JsonNode> array(String path) {
            var value = data.at(path);
            if (value.isMissingNode() || value.isNull()) {
                return List.of();
            }
            if (!value.isArray()) {
                issue(Code.INVALID_FIELD_TYPE, path, null);
                return List.of();
            }
            var result = new ArrayList<JsonNode>();
            value.forEach(result::add);
            return result;
        }

        void issue(Code code, String path, String cardName) { issues.add(new Issue(id, code, path, cardName)); }
    }

    public record Report(List<Application> applications, List<Issue> issues) { }
    public record Application(V2SourceReader.SourceName source, Review review, Boolean cardCreated,
                              String cardCreationStatus, List<Association> associations) { }
    public record Review(String status, String reason, String reviewedBy, String reviewedAt) {
        @Override
        public String toString() { return "Review[private historical review fields]"; }
    }
    /** EXPLICIT_MATCH proves this pair's fields only; the migration planner decides how to handle issues. */
    public record Association(String qsoRecordName, String cardVersions, String declaredCardName,
                              String itemCreationStatus, LinkState state, List<String> candidateCardNames) {
        private Association withState(LinkState next) {
            return new Association(qsoRecordName, cardVersions, declaredCardName, itemCreationStatus,
                next, candidateCardNames);
        }
    }
    public record Issue(V2SourceReader.SourceName source, Code code, String path, String cardRecordName) { }

    public enum LinkState { EXPLICIT_MATCH, HISTORY_CREATED_PLACEHOLDER, NO_EXPLICIT_LINK, MISSING_CARD, CONFLICT }

    public enum Code {
        INVALID_SOURCE_IDENTITY, DUPLICATE_SOURCE, INVALID_FIELD_TYPE, UNKNOWN_REVIEW_STATUS,
        UNKNOWN_CARD_CREATION_STATUS, UNKNOWN_ITEM_CREATION_STATUS, APPLICATION_CALLSIGN_MISSING,
        APPLICATION_SCENE_MISMATCH, CARD_SELECTION_MISSING, HISTORY_LINK_REQUIRES_REVIEW,
        CARD_CREATED_WITHOUT_LINK, CARD_CREATION_FLAG_CONTRADICTION, REVIEW_CREATION_CONTRADICTION,
        APPROVED_LINK_UNRESOLVED, CARD_REFERENCE_MISSING, CARD_LINK_MISMATCH, CARD_LINK_COMPETITION,
        QSL_ITEMS_MISSING, QSL_ITEM_INVALID, DUPLICATE_QSO_ITEM, DUPLICATE_QSO_RESULT,
        QSL_RESULT_ITEM_MISMATCH, QSL_SUCCESS_WITHOUT_CARD, QSL_RESULT_UNRESOLVED,
        QSL_RESULT_CARD_CONTRADICTION, CARD_CREATION_SUMMARY_CONTRADICTION
    }
}
