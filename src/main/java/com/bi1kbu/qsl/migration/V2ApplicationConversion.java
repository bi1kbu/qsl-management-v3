package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationAllocation;
import com.bi1kbu.qsl.application.ApplicationFulfilment;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.application.PublicQsoFields;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.qso.Qso;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import run.halo.app.extension.Unstructured;

/** Builds new objects from an inspected source and resolved target dependencies; performs no writes. */
public final class V2ApplicationConversion {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2ApplicationConversion() { }

    public record CardKey(String sourceCardName, String cardVersion) { }
    public record Targets(String callsignId, String stationCallsign, ZoneId sourceZone,
                          Map<String, CardDesign> designs, Map<String, Qso> qsos, Map<CardKey, Card> cards) { }
    public record CardLink(String cardId, Card.ApplicationSource source) { }
    public record Result(CardApplication application, List<CardLink> cardLinks) { }

    /** Delivery is resolved separately from the old address-book/bureau references, without guessing. */
    public static Result convert(Unstructured source, V2ApplicationDisposition.Entry plan,
                                  Targets targets, CardApplication.Delivery delivery) {
        if (plan.targetState() == null || !plan.problems().isEmpty()) {
            throw invalid("/status", "UNRESOLVED_DISPOSITION");
        }
        JsonNode raw = JSON.valueToTree(source.getData());
        if (!plan.source().name().equals(text(raw, "/metadata/name"))
            || !plan.source().kind().equals(text(raw, "/kind"))
            || !(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion"))) {
            throw invalid("/metadata/name", "SOURCE_IDENTITY_MISMATCH");
        }
        if (delivery == null || delivery.route() == null) {
            throw invalid("/spec", "DELIVERY_UNRESOLVED");
        }
        boolean eyeball = plan.source().kind().equals("ExchangeRequest");
        var kind = eyeball ? CardApplication.Kind.EYEBALL : CardApplication.Kind.QSL;
        Instant submittedAt = eyeball ? creationTime(raw) : localTime(raw, "/spec/submittedAt", targets.sourceZone());
        if (eyeball && submittedAt == null && !terminal(plan.targetState())) {
            throw invalid("/metadata/creationTimestamp", "UNFINISHED_APPLICATION_TIME_REQUIRED");
        }
        String call = text(raw, "/spec/callSign");
        if (call == null) { throw invalid("/spec/callSign", "CALLSIGN_REQUIRED"); }
        String expectedCall = call.trim().toUpperCase(Locale.ROOT);
        var selections = selections(raw, eyeball, targets, expectedCall);
        var application = new CardApplication();
        application.setMetadata(RequestIdentity.metadata(targetId(targets.callsignId(), plan.source())));
        application.setSpec(new CardApplication.Spec(targets.callsignId(), kind, targets.stationCallsign(),
            expectedCall, submittedAt, selections, delivery,
            text(raw, eyeball ? "/spec/email" : "/spec/notificationEmail"), text(raw, "/spec/remarks"), null));
        if (plan.reviewState() == CardApplication.State.APPROVED || plan.reviewState() == CardApplication.State.REJECTED) {
            application.decide(new CardApplication.Decision(plan.reviewState(), text(raw, "/status/reviewedBy"),
                localTime(raw, "/status/reviewedAt", targets.sourceZone()), text(raw, "/status/reviewReason")));
        }
        application.setState(plan.targetState());
        var allocations = new ArrayList<ApplicationAllocation>();
        var results = new ArrayList<ApplicationFulfilment.Result>();
        var links = new ArrayList<CardLink>();
        var cardIds = new HashSet<String>();
        for (var binding : plan.cardBindings()) {
            var design = design(targets, binding.cardVersion());
            var card = targets.cards().get(new CardKey(binding.sourceCardName(), binding.cardVersion()));
            if (card == null || !targets.callsignId().equals(card.getSpec().callsignId())
                || !design.getMetadata().getName().equals(card.getSpec().cardDesignId())
                || !cardIds.add(card.getMetadata().getName())
                || card.type() != (eyeball ? Card.Type.EYEBALL_ONLINE : Card.Type.QSL)) {
                throw invalid("/status", "TARGET_CARD_RELATION_MISMATCH");
            }
            var qsos = eyeball ? List.<CardBuildTask.QsoHint>of()
                : List.of(hint(qso(targets, binding.sourceQsoName())));
            if (!eyeball && !card.getSpec().qsoSnapshots().stream().map(Card.QsoSnapshot::qsoId)
                .collect(java.util.stream.Collectors.toSet()).equals(Set.of(qsos.getFirst().qsoId()))) {
                throw invalid("/status", "TARGET_CARD_QSO_MISMATCH");
            }
            if (eyeball ? !sameCall(expectedCall, card.getEyeball().fields().call())
                : card.getSpec().qsoSnapshots().stream().anyMatch(snapshot -> !sameCall(expectedCall, snapshot.fields().call()))) {
                throw invalid("/status", "TARGET_CARD_CALLSIGN_MISMATCH");
            }
            var allocation = new ApplicationAllocation(allocations.size() + 1, design.getMetadata().getName(), qsos);
            allocations.add(allocation);
            var cardSource = new Card.ApplicationSource(application.getMetadata().getName(),
                allocation.commandId(application.getMetadata().getName()), allocation.number());
            if (card.getApplicationSource() != null && !cardSource.equals(card.getApplicationSource())) {
                throw invalid("/status", "TARGET_CARD_RELATION_MISMATCH");
            }
            links.add(new CardLink(card.getMetadata().getName(), cardSource));
            // Old eyeball status times can mark a reused card; they are not creation evidence.
            // QSL item results have no creation actor/time either. Original status stays in reconciliation.
            results.add(new ApplicationFulfilment.Result(allocation.number(), ApplicationFulfilment.ItemState.CREATED,
                card.getMetadata().getName(), null, null, null));
        }
        appendUncreated(plan, targets, eyeball, allocations);
        application.setAllocations(allocations);
        application.setItemResults(results);
        // No progress token, subscription, notices or Run: migration is not a new submission/execution.
        return new Result(application, List.copyOf(links));
    }

    private static List<CardApplication.Selection> selections(JsonNode raw, boolean eyeball, Targets targets, String expectedCall) {
        var selected = new ArrayList<CardApplication.Selection>();
        if (eyeball) {
            for (String version : V2ApplicationInspection.versions(text(raw, "/spec/cardVersion"))) {
                var design = design(targets, version);
                selected.add(new CardApplication.Selection(null, null, null, design.getMetadata().getName(),
                    design.getSpec().name(), design.getSpec().designVersion()));
            }
        } else {
            var items = raw.at("/spec/qsoItems");
            if (!items.isArray()) { throw invalid("/spec/qsoItems", "SELECTIONS_REQUIRED"); }
            for (var item : items) {
                var qso = qso(targets, text(item, "/qsoRecordName"));
                if (!sameCall(expectedCall, qso.getSpec().fields().call())) {
                    throw invalid("/spec/qsoItems", "TARGET_QSO_CALLSIGN_MISMATCH");
                }
                var design = design(targets, text(item, "/cardVersion"));
                selected.add(new CardApplication.Selection(qso.getMetadata().getName(), qso.getBusinessRevision(),
                    PublicQsoFields.from(qso.getSpec().fields()), design.getMetadata().getName(),
                    design.getSpec().name(), design.getSpec().designVersion()));
            }
        }
        if (selected.isEmpty()) { throw invalid("/spec", "SELECTIONS_REQUIRED"); }
        return List.copyOf(selected);
    }

    private static void appendUncreated(V2ApplicationDisposition.Entry plan, Targets targets, boolean eyeball,
                                         List<ApplicationAllocation> allocations) {
        if (terminal(plan.targetState())) {
            if (!plan.uncreatedItems().isEmpty()) { throw invalid("/status", "CLOSED_APPLICATION_HAS_PENDING_ITEMS"); }
            return;
        }
        if (eyeball) {
            for (var item : plan.uncreatedItems()) {
                var design = design(targets, item.cardVersion());
                allocations.add(new ApplicationAllocation(allocations.size() + 1, design.getMetadata().getName(), List.of()));
            }
            return;
        }
        // Preserve the old one-QSO-per-card reservation until normal build confirmation.
        for (var item : plan.uncreatedItems()) {
            var design = design(targets, item.cardVersion());
            var qso = qso(targets, item.sourceQsoName());
            allocations.add(new ApplicationAllocation(allocations.size() + 1, design.getMetadata().getName(),
                List.of(hint(qso))));
        }
    }

    private static CardBuildTask.QsoHint hint(Qso qso) {
        var fields = PublicQsoFields.from(qso.getSpec().fields());
        return new CardBuildTask.QsoHint(qso.getMetadata().getName(), qso.getBusinessRevision(), fields.stationCallsign(),
            fields.call(), fields.qsoDate(), fields.timeOn(), fields.mode(), fields.band(), fields.freq());
    }

    private static CardDesign design(Targets targets, String name) {
        var value = targets.designs().get(name);
        if (value == null || !targets.callsignId().equals(value.getSpec().callsignId())) {
            throw invalid("/spec/cardVersion", "TARGET_DESIGN_UNRESOLVED");
        }
        return value;
    }

    private static Qso qso(Targets targets, String name) {
        var value = targets.qsos().get(name);
        if (value == null || !targets.callsignId().equals(value.getSpec().callsignId()) || value.getBusinessRevision() == null) {
            throw invalid("/spec/qsoItems", "TARGET_QSO_UNRESOLVED");
        }
        return value;
    }

    private static boolean terminal(CardApplication.State state) {
        return state == CardApplication.State.COMPLETED || state == CardApplication.State.REJECTED;
    }

    private static boolean sameCall(String expected, String actual) {
        return actual != null && expected.equals(actual.trim().toUpperCase(Locale.ROOT));
    }

    private static Instant localTime(JsonNode raw, String path, ZoneId sourceZone) {
        var value = V2ServerTime.convert(text(raw, path), sourceZone);
        if (value.problem() != null) { throw invalid(path, value.problem().name()); }
        return value.instant();
    }

    private static Instant creationTime(JsonNode raw) {
        String value = text(raw, "/metadata/creationTimestamp");
        if (value == null) { return null; }
        try { return Instant.parse(value); }
        catch (DateTimeParseException error) { throw invalid("/metadata/creationTimestamp", "INVALID_TIME"); }
    }

    private static String text(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        return value.textValue().isBlank() ? null : value.textValue();
    }

    private static String targetId(String scope, V2SourceReader.SourceName source) {
        String identity = RequestIdentity.digest(V2SourceCatalog.GROUP, source.kind(), source.name());
        return RequestIdentity.name("application", scope, UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString());
    }

    private static InvalidConversion invalid(String path, String code) { return new InvalidConversion(path, code); }

    public static final class InvalidConversion extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidConversion(String path, String code) {
            super("2.3.35 application requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
