package com.bi1kbu.qsl.exportcsv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.api.TableOrder;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.ReceivedCardLinks;
import com.bi1kbu.qsl.eyeball.EyeballActivityService;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.eyeball.EyeballService;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedImages;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.received.ReceivedQuery;
import com.bi1kbu.qsl.received.ReceivedService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class RecordCsvSelectionTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final CardOperations cardOperations = new CardOperations(new QslMaintenance());
    private final ReceivedOperations receivedOperations = new ReceivedOperations(new QslMaintenance());
    private final ReceivedService received = new ReceivedService(client, callsigns, receivedOperations, mock(AuditWriter.class),
        mock(ReceivedImages.class), cardOperations, mock(ReceivedCardLinks.class), (actor, event) -> Mono.empty());
    private final EyeballService eyeballs = new EyeballService(client, callsigns, cardOperations, mock(AuditWriter.class),
        mock(EyeballActivityService.class));
    private final Actor reader = new Actor("reader", false, false, true);
    private final CallsignInstance instance = new CallsignInstance();

    @BeforeEach
    void setup() {
        cardOperations.indexesReady(); receivedOperations.indexesReady();
        instance.setMetadata(RequestIdentity.metadata("a"));
        instance.setSpec(new CallsignInstance.Spec("BI1AAA", "owner", "activity", true, false,
            "owner", Instant.EPOCH, "owner", Instant.EPOCH, Instant.EPOCH, 0));
        when(callsigns.requireAccessible(reader, "a")).thenReturn(Mono.just(instance));
        when(callsigns.permissions(reader, instance)).thenReturn(Mono.just(permissions(false, false)));
    }

    @Test
    void receivedSelectionUsesFullScopedFilterAndPreservesItsOrderAcrossPages() {
        var query = ReceivedQuery.of(ReceivedItem.Kind.QSL, null, "bg4abc/P", null, null, null, 1, 100);
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", "a"))
            .andQuery(equal("softDeleted", "false")).andQuery(equal("spec.fields.kind", "QSL"))
            .andQuery(equal("callSubject", "BG4ABC")).build();
        when(client.listAll(ReceivedItem.class, options, TableOrder.by("spec.fields.receivedDate", Sort.Direction.ASC)))
            .thenReturn(Flux.range(1, 123).map(index -> item(index, "a", false)));
        var rows = received.selectForExport(reader, "a", query, false, "DATE", "ASC").block(Duration.ofSeconds(2));
        assertThat(rows).hasSize(123);
        assertThat(rows.getFirst().id()).isEqualTo("received-1");
        assertThat(rows.getLast().id()).isEqualTo("received-123");
        assertThat(rows).allMatch(row -> row.callsignId().equals("a") && !row.softDeleted());
    }

    @Test
    void receivedHiddenExportRequiresManagementOrBlockedSuperuserRead() {
        var query = ReceivedQuery.of(null, null, null, null, null, null, 1, 100);
        status(403, () -> received.selectForExport(reader, "a", query, true, null, null).block());
        verifyNoInteractions(client);
        when(callsigns.permissions(reader, instance)).thenReturn(Mono.just(permissions(true, false)));
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(item(1, "a", true)));
        assertThat(received.selectForExport(reader, "a", query, true, null, null).block()).hasSize(1);
        var s = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(), true, true,
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), s.grantGeneration()));
        when(callsigns.permissions(reader, instance)).thenReturn(Mono.just(permissions(false, true)));
        assertThat(received.selectForExport(reader, "a", query, true, null, null).block()).hasSize(1);
    }

    @Test
    void bothSelectionsRejectOverflowWithoutReturningTheFirstFiveThousand() {
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.range(1, 5001).map(index -> item(index, "a", false)));
        var query = ReceivedQuery.of(null, null, null, null, null, null, 1, 100);
        status(400, () -> received.selectForExport(reader, "a", query, false, null, null).block());
        when(client.listAll(eq(EyeballExchange.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.range(1, 5001).map(index -> eye(index, "a")));
        status(400, () -> eyeballs.selectForExport(reader, "a", null, null).block());
        when(client.listAll(eq(EyeballExchange.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.range(1, 5000).map(index -> eye(index, "a")));
        assertThat(eyeballs.selectForExport(reader, "a", null, null).block()).hasSize(5000);
    }

    @Test
    void eyeballSelectionKeepsKindScopeAndRequestedIdSort() {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", "a"))
            .andQuery(equal("kind", "ONLINE")).build();
        when(client.listAll(EyeballExchange.class, options, TableOrder.by("metadata.name", Sort.Direction.ASC)))
            .thenReturn(Flux.range(1, 150).map(index -> eye(index, "a")));
        var rows = eyeballs.selectForExport(reader, "a", EyeballExchange.Kind.ONLINE, "ASC").block(Duration.ofSeconds(2));
        assertThat(rows).hasSize(150);
        assertThat(rows.getLast().id()).isEqualTo("eye-150");
    }

    @Test
    void unavailablePermissionNeverReadsExportStorage() {
        when(callsigns.requireAccessible(reader, "a"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权限或实例已封锁")));
        var query = ReceivedQuery.of(null, null, null, null, null, null, 1, 100);
        status(403, () -> received.selectForExport(reader, "a", query, false, null, null).block());
        status(403, () -> eyeballs.selectForExport(reader, "a", null, null).block());
        verifyNoInteractions(client);
    }

    @Test
    void wrongScopeAndHiddenIndexResultsFailInsteadOfLeakingOrSilentlyDroppingRows() {
        var query = ReceivedQuery.of(null, null, null, null, null, null, 1, 100);
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(item(1, "a", false), item(2, "b", false)));
        status(503, () -> received.selectForExport(reader, "a", query, false, null, null).block());
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(item(1, "a", true)));
        status(503, () -> received.selectForExport(reader, "a", query, false, null, null).block());
        when(client.listAll(eq(EyeballExchange.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(eye(1, "b")));
        status(503, () -> eyeballs.selectForExport(reader, "a", null, null).block());
    }

    @Test
    void storageFailureAndEmptyResultsDoNotBecomeAnEmptySuccessfulFile() {
        var failure = new IllegalStateException("storage unavailable");
        when(client.listAll(eq(EyeballExchange.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.error(failure));
        assertThatThrownBy(() -> eyeballs.selectForExport(reader, "a", null, null).block()).isSameAs(failure);
        when(client.listAll(eq(EyeballExchange.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        status(400, () -> eyeballs.selectForExport(reader, "a", null, null).block());
    }

    private static ReceivedItem item(int number, String scope, boolean deleted) {
        var value = new ReceivedItem();
        value.setMetadata(RequestIdentity.metadata("received-" + number));
        value.setSpec(new ReceivedItem.Spec(scope, (long) number, new ReceivedFields(ReceivedItem.Kind.QSL,
            "BG4ABC/P", "2026-12-07", null, "PRIVATE_DETAIL_NOTE"), "reader", Instant.EPOCH, "reader", Instant.EPOCH));
        value.setSoftDeleted(deleted);
        return value;
    }
    private static EyeballExchange eye(int number, String scope) {
        var value = new EyeballExchange();
        value.setMetadata(RequestIdentity.metadata("eye-" + number));
        value.setSpec(new EyeballExchange.Spec(scope, "现场记录", new EyeballFields("BI1AAA", "BG4ABC/P", "2026-12-07", "12:30", null, null),
            "reader", Instant.EPOCH, "reader", Instant.EPOCH));
        return value;
    }
    private static ApiModels.InstancePermissions permissions(boolean manage, boolean audit) {
        return new ApiModels.InstancePermissions(false, false, false, false, false, manage,
            false, audit, false, false, false, false, false);
    }
    private static void status(int code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
