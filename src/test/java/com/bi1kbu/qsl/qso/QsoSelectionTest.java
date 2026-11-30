package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

class QsoSelectionTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final QsoOperations gate = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final QsoSelection selection = new QsoSelection(client, callsigns, gate, mock(QsoRecordTags.class));
    private final Actor reader = new Actor("reader", false, false, true);
    private final CallsignInstance instance = new CallsignInstance();

    @BeforeEach void setup() {
        gate.indexesReady();
        instance.setSpec(new CallsignInstance.Spec("BI1ABC", "owner", "activity", true, false,
            "owner", null, "owner", null, null, 0));
        when(callsigns.requireAccessible(reader, "instance-a")).thenReturn(Mono.just(instance));
        permissions(false);
    }

    @Test void ordinaryReadAccessCanSelectRecordsWithoutOperatePermission() {
        when(client.fetch(Qso.class, "qso-a")).thenReturn(Mono.just(qso("qso-a", "instance-a", false)));
        assertThat(selection.select(reader, "instance-a", List.of("qso-a"), QsoQuery.page(1, 20), false).block()).hasSize(1);
    }

    @Test void noPartialExportWhenOneSelectedRecordBelongsToAnotherInstance() {
        when(client.fetch(Qso.class, "qso-a")).thenReturn(Mono.just(qso("qso-a", "instance-a", false)));
        when(client.fetch(Qso.class, "qso-b")).thenReturn(Mono.just(qso("qso-b", "instance-b", false)));
        status(() -> selection.select(reader, "instance-a", List.of("qso-a", "qso-b"),
            QsoQuery.page(1, 20), false).block(), HttpStatus.NOT_FOUND);
    }

    @Test void deletedExportsRequireManageAndExplicitDeletedScope() {
        status(() -> selection.select(reader, "instance-a", List.of("qso-a"),
            QsoQuery.page(1, 20), true).block(), HttpStatus.FORBIDDEN);
        verifyNoInteractions(client);
        permissions(true);
        when(client.fetch(Qso.class, "qso-a")).thenReturn(Mono.just(qso("qso-a", "instance-a", true)));
        status(() -> selection.select(reader, "instance-a", List.of("qso-a"),
            QsoQuery.page(1, 20), false).block(), HttpStatus.NOT_FOUND);
        assertThat(selection.select(reader, "instance-a", List.of("qso-a"), QsoQuery.page(1, 20), true).block()).hasSize(1);
    }

    @Test void buildPreviewCanExcludeSelectedDeletedQsoOnlyWithManagementPermission() {
        when(client.fetch(Qso.class, "qso-a")).thenReturn(Mono.just(qso("qso-a", "instance-a", true)));
        when(callsigns.requireManagement(reader, "instance-a", PermissionNode.P02))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无管理权限")));
        status(() -> selection.selectForCardBuild(reader, "instance-a", List.of("qso-a"),
            QsoQuery.page(1, 20)).block(), HttpStatus.FORBIDDEN);

        when(callsigns.requireManagement(reader, "instance-a", PermissionNode.P02))
            .thenReturn(Mono.just(instance));
        assertThat(selection.selectForCardBuild(reader, "instance-a", List.of("qso-a"),
            QsoQuery.page(1, 20)).block()).singleElement()
            .satisfies(qso -> assertThat(qso.getDeleted()).isTrue());
    }

    @Test void moreThanFiveThousandFilteredResultsRejectBeforeLoadingAnyQso() {
        when(client.listAllNames(eq(Qso.class), any(), any()))
            .thenReturn(Flux.range(1, 5001).map(number -> "qso-" + number));
        status(() -> selection.select(reader, "instance-a", null, QsoQuery.page(1, 20), false).block(), HttpStatus.BAD_REQUEST);
        verify(client, never()).fetch(eq(Qso.class), any());
    }

    @Test void exactlyFiveThousandResultsAreNotLimitedToTheListPageSize() {
        when(client.listAllNames(eq(Qso.class), any(), any()))
            .thenReturn(Flux.range(1, 5000).map(number -> "qso-" + number));
        when(client.fetch(eq(Qso.class), any())).thenAnswer(call -> Mono.just(qso(call.getArgument(1), "instance-a", false)));
        assertThat(selection.select(reader, "instance-a", null, QsoQuery.page(1, 20), false).block()).hasSize(5000);
    }

    @Test void emptyAndDuplicateSelectionsDoNotBecomeUnfilteredExports() {
        status(() -> selection.select(reader, "instance-a", List.of(), QsoQuery.page(1, 20), false).block(), HttpStatus.BAD_REQUEST);
        status(() -> selection.select(reader, "instance-a", List.of("qso-a", "qso-a"),
            QsoQuery.page(1, 20), false).block(), HttpStatus.BAD_REQUEST);
        verifyNoInteractions(client);
    }

    private void permissions(boolean manage) {
        when(callsigns.permissions(reader, instance)).thenReturn(Mono.just(new ApiModels.InstancePermissions(
            false, false, false, manage, false, false, false, false, false, false, false, false, false)));
    }

    private static Qso qso(String id, String instance, boolean deleted) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata(id));
        qso.setSpec(new Qso.Spec(instance, "activity", null, "owner", null, "owner", null));
        qso.setDeleted(deleted);
        return qso;
    }

    private static void status(Runnable action, HttpStatus status) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode()).isEqualTo(status));
    }
}
