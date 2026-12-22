package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.reference.ReferenceContribution;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ApplicationSelectionReaderTest {
    private static final String INSTANCE = "instance-a";
    private static final String CALL = "JA1ABC/QRP";
    private static final Instant AT = Instant.parse("2026-11-11T01:02:03Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CardOperations cardOperations = new CardOperations(maintenance);
    private final QsoOperations qsoOperations = new QsoOperations(maintenance);
    private final ApplicationSelectionReader reader =
        new ApplicationSelectionReader(client, qsoOperations);
    private final Map<String, CardDesign> designs = new LinkedHashMap<>();
    private final Map<String, Qso> qsos = new LinkedHashMap<>();
    private final Map<String, Card> cards = new LinkedHashMap<>();
    private final List<ListOptions> occupancyQueries = new ArrayList<>();
    private ReadFailure failingRead;
    private final IllegalStateException persistenceFailure = new IllegalStateException("persistence unavailable");

    @BeforeEach
    void storage() {
        cardOperations.indexesReady();
        qsoOperations.indexesReady();
        designs.put("design-a", design(INSTANCE, new CardDesign.Usages(true, false, false), true, false));
        qsos.put("qso-a", qso("qso-a", INSTANCE, "BI1KBU/P", CALL));
        when(client.fetch(eq(CardDesign.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            failingRead == ReadFailure.DESIGN ? Mono.error(persistenceFailure)
                : Mono.justOrEmpty(designs.get(call.getArgument(1)))));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call -> Mono.defer(() ->
            failingRead == ReadFailure.QSO ? Mono.error(persistenceFailure)
                : Mono.justOrEmpty(qsos.get(call.getArgument(1)))));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                ListOptions options = call.getArgument(1);
                var possibleQueries = qsos.keySet().stream().map(ApplicationSelectionReaderTest::occupancy).toList();
                assertThat(options).as("card occupancy must constrain both instance and current QSO")
                    .isIn(possibleQueries);
                assertThat((Sort) call.getArgument(2)).isEqualTo(Sort.unsorted());
                occupancyQueries.add(options);
                if (failingRead == ReadFailure.OCCUPANCY) { return Flux.error(persistenceFailure); }
                String qsoId = qsos.keySet().stream().filter(id -> occupancy(id).equals(options))
                    .findFirst().orElseThrow();
                return Flux.fromStream(cards.values().stream()
                    .filter(card -> INSTANCE.equals(card.getSpec().callsignId()))
                    .filter(card -> card.currentQsoIds().contains(qsoId)));
            }));
    }

    @AfterEach
    void neverWritesAnyBusinessOrStockObject() {
        verify(client, never()).create(any(AbstractExtension.class));
        verify(client, never()).update(any(AbstractExtension.class));
        verify(client, never()).delete(any(AbstractExtension.class));
    }

    @Test
    void retainsBusinessRevisionAndOnlyThePublicQsoSnapshotWithoutChangingInventory() {
        cards.put("other-qso-card", card("other-qso-card", INSTANCE, "qso-elsewhere", false, false));
        String before = JSON.writeValueAsString(List.of(designs, qsos, cards));

        var result = reader.read(INSTANCE, input(Kind.QSL, CALL, "qso-a")).block();

        assertThat(result).singleElement().satisfies(selected -> {
            assertThat(selected.qsoId()).isEqualTo("qso-a");
            assertThat(selected.qsoRevision()).isEqualTo("business-qso-a");
            assertThat(selected.qsoRevision()).isNotEqualTo(qsos.get("qso-a").getMetadata().getVersion().toString());
            assertThat(selected.designId()).isEqualTo("design-a");
            assertThat(selected.designName()).isEqualTo("测试卡款");
            assertThat(selected.designVersion()).isEqualTo("v3");
            String encoded = JSON.writeValueAsString(selected);
            assertThat(encoded).doesNotContain("PRIVATE_", "address", "details");
            assertThat(JSON.readTree(encoded).get("qso")).isEqualTo(JSON.readTree("""
                {"stationCallsign":"BI1KBU/P","call":"JA1ABC/QRP","qsoDate":"2026-11-10",
                 "timeOn":"23:59:01","mode":"SSB","band":"20m","freq":"14.25","qth":"上海"}
                """));
        });
        assertThat(occupancyQueries).containsExactly(occupancy("qso-a"));
        assertThat(JSON.writeValueAsString(List.of(designs, qsos, cards))).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"QSL,true,false,false", "QSL,true,false,true", "QSL,true,true,true",
        "EYEBALL,false,true,false", "EYEBALL,false,true,true", "EYEBALL,true,true,true"})
    void acceptsTheExplicitUsageAndOnlineEyeballDoesNotRequireQso(
        Kind kind, boolean qsl, boolean online, boolean offline) {
        designs.put("design-a", design(INSTANCE, new CardDesign.Usages(qsl, online, offline), true, false));

        var result = reader.read(INSTANCE, input(kind, CALL, kind == Kind.QSL ? "qso-a" : null)).block();

        assertThat(result).singleElement().satisfies(selected -> {
            assertThat(selected.designId()).isEqualTo("design-a");
            if (kind == Kind.EYEBALL) {
                assertThat(selected.qsoId()).isNull();
                assertThat(selected.qsoRevision()).isNull();
                assertThat(selected.qso()).isNull();
            } else {
                assertThat(selected.qsoId()).isEqualTo("qso-a");
            }
        });
        if (kind == Kind.EYEBALL) {
            verify(client, never()).fetch(eq(Qso.class), anyString());
            assertThat(occupancyQueries).isEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource(UnavailableDesign.class)
    void rejectsForeignDisabledDeletedOrUnsettledDesign(UnavailableDesign condition) {
        switch (condition) {
            case FOREIGN_INSTANCE -> designs.put("design-a", design("instance-b", new CardDesign.Usages(true, false, false), true, false));
            case DISABLED -> designs.put("design-a", design(INSTANCE, new CardDesign.Usages(true, false, false), false, false));
            case DELETED -> designs.put("design-a", design(INSTANCE, new CardDesign.Usages(true, false, false), true, true));
            case PENDING_AUDIT -> designs.get("design-a").setPendingAudit(audit("CardDesign", "design-a"));
            case MISSING -> designs.remove("design-a");
        }

        conflict(() -> reader.read(INSTANCE, input(Kind.QSL, CALL, "qso-a")).block());

        verify(client, never()).fetch(eq(Qso.class), anyString());
        assertThat(occupancyQueries).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"QSL,false,true,false", "QSL,false,false,true", "QSL,false,false,false",
        "EYEBALL,true,false,false", "EYEBALL,false,false,true", "EYEBALL,true,false,true",
        "EYEBALL,false,false,false"})
    void rejectsDisabledApplicationUsageEvenWhenOfflineEyeballIsAllowed(
        Kind kind, boolean qsl, boolean online, boolean offline) {
        designs.put("design-a", design(INSTANCE, new CardDesign.Usages(qsl, online, offline), true, false));

        conflict(() -> reader.read(INSTANCE, input(kind, CALL, kind == Kind.QSL ? "qso-a" : null)).block());

        verify(client, never()).fetch(eq(Qso.class), anyString());
        assertThat(occupancyQueries).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(UnavailableQso.class)
    void rejectsForeignDeletedUnsettledOrIncompleteQso(UnavailableQso condition) {
        switch (condition) {
            case FOREIGN_INSTANCE -> qsos.put("qso-a", qso("qso-a", "instance-b", "BI1KBU/P", CALL));
            case DELETED -> qsos.get("qso-a").setDeleted(true);
            case PENDING_AUDIT -> qsos.get("qso-a").setPendingAudit(audit("Qso", "qso-a"));
            case PENDING_REFERENCE -> qsos.get("qso-a").setPendingReference(new ReferenceContribution(
                "pending-reference", "JA1ABC", "owner", AT, List.of(), Map.of()));
            case MISSING_STATION_CALL -> qsos.put("qso-a", qso("qso-a", INSTANCE, null, CALL));
            case BLANK_STATION_CALL -> qsos.put("qso-a", qso("qso-a", INSTANCE, " \t ", CALL));
            case MISSING -> qsos.remove("qso-a");
        }

        conflict(() -> reader.read(INSTANCE, input(Kind.QSL, CALL, "qso-a")).block());

        assertThat(occupancyQueries).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"JA1ABC/QRP,JA1ABC", "JA1ABC,JA1ABC/QRP", "JA1ABC/QRP,JA1ABC/P"})
    void matchesTheCounterpartSubjectWithoutRewritingTheFullCallsign(String requested, String stored) {
        qsos.put("qso-a", qso("qso-a", INSTANCE, "BI1KBU/P", stored));

        var selections = reader.read(INSTANCE, input(Kind.QSL, requested, "qso-a")).block();

        assertThat(selections).singleElement().satisfies(selected -> assertThat(selected.qso().call()).isEqualTo(stored));
        assertThat(occupancyQueries).containsExactly(occupancy("qso-a"));
    }

    @Test
    void matchesTheNormalizedFullCallsignWhilePreservingTheStoredPublicValue() {
        qsos.put("qso-a", qso("qso-a", INSTANCE, "BI1KBU/P", "ja1abc/qrp"));

        var result = reader.read(INSTANCE, input(Kind.QSL, CALL, "qso-a")).block();

        assertThat(result).singleElement().satisfies(selected ->
            assertThat(selected.qso().call()).isEqualTo("ja1abc/qrp"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void currentQsoAssociationBlocksAnotherRequestEvenWhenTheCardIsSoftDeleted(boolean deleted) {
        cards.put("occupied", card("occupied", INSTANCE, "qso-a", false, deleted));

        conflict(() -> reader.read(INSTANCE, input(Kind.QSL, CALL, "qso-a")).block());

        assertThat(occupancyQueries).containsExactly(occupancy("qso-a"));
    }

    @Test
    void occupancyIgnoresOtherInstancesOtherQsosAndEndedCurrentAssociations() {
        cards.put("foreign", card("foreign", "instance-b", "qso-a", false, false));
        cards.put("different-qso", card("different-qso", INSTANCE, "qso-other", false, false));
        cards.put("released", card("released", INSTANCE, "qso-a", true, false));
        var voided = card("voided", INSTANCE, "qso-a", false, false);
        voided.setVoiding(new Card.Voiding(1L, "voided", "owner", AT));
        cards.put("voided", voided);

        assertThat(reader.read(INSTANCE, input(Kind.QSL, CALL, "qso-a")).block()).hasSize(1);

        assertThat(occupancyQueries).containsExactly(occupancy("qso-a"));
    }

    @Test
    void aLaterInvalidSelectionFailsTheWholeReadInsteadOfReturningAPartialSnapshot() {
        var second = qso("qso-b", INSTANCE, "BI1KBU/P", CALL);
        second.setDeleted(true);
        qsos.put("qso-b", second);
        var request = input(Kind.QSL, CALL, "qso-a");
        var selections = List.of(new ApplicationSubmission.Selection("qso-a", "design-a"),
            new ApplicationSubmission.Selection("qso-b", "design-a"));
        request = new ApplicationSubmission(request.requestId(), request.progressToken(), request.kind(),
            request.call(), selections, request.delivery(), request.email(), request.message());
        var finalRequest = request;

        conflict(() -> reader.read(INSTANCE, finalRequest).block());

        assertThat(occupancyQueries).containsExactly(occupancy("qso-a"));
    }

    @ParameterizedTest
    @EnumSource(ReadFailure.class)
    void persistenceFailuresPropagateInsteadOfBecomingEmptySelections(ReadFailure failure) {
        failingRead = failure;

        assertThatThrownBy(() -> reader.read(INSTANCE, input(Kind.QSL, CALL, "qso-a")).block())
            .isSameAs(persistenceFailure);
    }

    @Test
    void publicResolutionConcealsIdsAndPinsTheSourceRevisionUntilTheNormalSelectionRead() {
        publicSources();
        var input = publicInput();

        var resolved = reader.resolvePublic(INSTANCE, input).block();
        assertThat(resolved.command().selections()).containsExactly(new ApplicationSubmission.Selection("qso-a", "design-a"));
        assertThat(resolved.revisions()).containsExactlyEntriesOf(Map.of("qso-a", "business-qso-a"));
        assertThat(reader.read(INSTANCE, resolved.command(), resolved.revisions()).block()).hasSize(1);

        qsos.get("qso-a").setBusinessRevision("changed-after-resolution");
        conflict(() -> reader.read(INSTANCE, resolved.command(), resolved.revisions()).block());
        conflict(() -> reader.resolvePublic(INSTANCE, input).block());
    }

    @Test
    void suppressedQsoCannotBeSubmittedDirectlyOrThroughAPreviouslyResolvedReference() {
        publicSources();
        var resolved = reader.resolvePublic(INSTANCE, publicInput()).block();
        qsos.get("qso-a").setCardSuppressed(true);

        conflict(() -> reader.read(INSTANCE, input(Kind.QSL, CALL, "qso-a")).block());
        conflict(() -> reader.read(INSTANCE, resolved.command(), resolved.revisions()).block());

        assertThat(qsos.get("qso-a").getBusinessRevision()).isEqualTo("business-qso-a");
        assertThat(occupancyQueries).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "call", "deleted", "revision"})
    void oldOrForeignPublicQsoReferencesCannotResolve(String change) {
        publicSources();
        var input = publicInput();
        if (change.equals("scope")) { qsos.put("qso-a", qso("qso-a", "another-instance", "BI1KBU/P", CALL)); }
        if (change.equals("call")) { qsos.put("qso-a", qso("qso-a", INSTANCE, "BI1KBU/P", "JA1ABCD")); }
        if (change.equals("deleted")) { qsos.get("qso-a").setDeleted(true); }
        if (change.equals("revision")) { qsos.get("qso-a").setBusinessRevision(null); }

        conflict(() -> reader.resolvePublic(INSTANCE, input).block());
    }

    @Test
    void publicSourceIndexFailureDoesNotBecomeAnUnmatchedOrEmptySelection() {
        publicSources();
        when(client.listAll(eq(Qso.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(persistenceFailure));

        assertThatThrownBy(() -> reader.resolvePublic(INSTANCE, publicInput()).block()).isSameAs(persistenceFailure);
    }

    @Test
    void publicEyeballResolvesOnlyTheDesignAndDoesNotQueryQsoRecords() {
        publicSources();
        designs.put("design-a", design(INSTANCE, new CardDesign.Usages(false, true, true), true, false));
        var original = input(Kind.EYEBALL, CALL, null);
        var input = new PublicModels.Submission(original.requestId(), original.progressToken(), original.kind(),
            original.call(), List.of(new PublicModels.Selection(null, PublicReferences.design(INSTANCE, "design-a"))),
            original.delivery(), original.email(), original.message());

        var resolved = reader.resolvePublic(INSTANCE, input).block();

        assertThat(resolved.revisions()).isEmpty();
        assertThat(resolved.command().selections()).containsExactly(new ApplicationSubmission.Selection(null, "design-a"));
        verify(client, never()).listAll(eq(Qso.class), any(ListOptions.class), any(Sort.class));
    }

    private void publicSources() {
        when(client.listAll(eq(CardDesign.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            assertThat((ListOptions) call.getArgument(1)).isEqualTo(ListOptions.builder()
                .andQuery(equal("spec.callsignId", INSTANCE)).andQuery(equal("deleted", "false")).build());
            return Flux.fromIterable(designs.values()).filter(value -> INSTANCE.equals(value.getSpec().callsignId())
                && !value.getSpec().isDeleted());
        });
        when(client.listAll(eq(Qso.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> {
            assertThat((ListOptions) call.getArgument(1)).isEqualTo(ListOptions.builder()
                .andQuery(equal("spec.callsignId", INSTANCE)).andQuery(equal("callSubject", "JA1ABC"))
                .andQuery(equal("deleted", "false")).build());
            return Flux.fromIterable(qsos.values()).filter(value -> INSTANCE.equals(value.getSpec().callsignId())
                && "JA1ABC".equals(CallsignSubject.recorded(value.getSpec().fields())) && !value.getDeleted());
        });
    }

    private PublicModels.Submission publicInput() {
        var input = input(Kind.QSL, CALL, "qso-a");
        return new PublicModels.Submission(input.requestId(), input.progressToken(), input.kind(), input.call(),
            List.of(new PublicModels.Selection(PublicReferences.qso(INSTANCE, "qso-a", "business-qso-a"),
                PublicReferences.design(INSTANCE, "design-a"))), input.delivery(), input.email(), input.message());
    }

    private static ListOptions occupancy(String qsoId) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", INSTANCE))
            .andQuery(equal("spec.currentQsoIds", qsoId)).build();
    }

    private static ApplicationSubmission input(Kind kind, String call, String qsoId) {
        return new ApplicationSubmission("request-a", "A".repeat(43), kind, call,
            List.of(new ApplicationSubmission.Selection(qsoId, "design-a")),
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("PRIVATE_RECIPIENT", null, "PRIVATE_DELIVERY_ADDRESS", null, null, null),
                null, null), "private@example.test", "PRIVATE_APPLICATION_MESSAGE");
    }

    private static CardDesign design(String instance, CardDesign.Usages usages, boolean enabled, boolean deleted) {
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata("design-a"));
        design.setSpec(new CardDesign.Spec(instance, "测试卡款", usages, "v3", enabled, deleted,
            2L, 100, "owner", AT, "owner", AT));
        return design;
    }

    private static Qso qso(String id, String instance, String stationCall, String call) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata(id));
        qso.getMetadata().setVersion(91L);
        qso.setBusinessRevision("business-" + id);
        qso.setSpec(new Qso.Spec(instance, "activity-a", fields(stationCall, call), "owner", AT, "owner", AT));
        return qso;
    }

    private static QsoFields fields(String stationCall, String call) {
        return new QsoFields(LocalDate.parse("2026-11-10"), "23:59:01", stationCall, call,
            "SSB", "20m", new BigDecimal("14.250"), "PRIVATE_MY_CITY", "PRIVATE_MY_GRID", "上海",
            "PRIVATE_POSTAL_ADDRESS", "PRIVATE_GRID", null, "PRIVATE_RIG", null,
            null, null, null, null, null, null);
    }

    private static Card card(String id, String instance, String qsoId, boolean released, boolean deleted) {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata(id));
        card.setSpec(new Card.Spec(instance, "design-a", "测试卡款",
            List.of(new Card.QsoSnapshot(qsoId, "activity-a", fields("BI1KBU/P", CALL), "activity")),
            Card.Stage.CREATION, released, deleted, null, null, "owner", AT, "owner", AT));
        return card;
    }

    private static AuditEvent audit(String resource, String id) {
        return new AuditEvent("audit-" + id, AT, "owner", INSTANCE, resource, id, "UPDATE", List.of());
    }

    private static void conflict(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    private enum UnavailableDesign { FOREIGN_INSTANCE, DISABLED, DELETED, PENDING_AUDIT, MISSING }
    private enum UnavailableQso {
        FOREIGN_INSTANCE, DELETED, PENDING_AUDIT, PENDING_REFERENCE, MISSING_STATION_CALL, BLANK_STATION_CALL, MISSING
    }
    private enum ReadFailure { DESIGN, QSO, OCCUPANCY }
}
