package com.bi1kbu.qsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationDeadlineService;
import com.bi1kbu.qsl.application.ApplicationFulfilmentService;
import com.bi1kbu.qsl.application.ApplicationOperations;
import com.bi1kbu.qsl.application.ApplicationEmailVerification;
import com.bi1kbu.qsl.application.ApplicationPublicRateLimits;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.audit.AuditRetentionService;
import com.bi1kbu.qsl.backup.BackupService;
import com.bi1kbu.qsl.backup.BackupJob;
import com.bi1kbu.qsl.migration.V2MigrationService;
import com.bi1kbu.qsl.bulkfill.FillService;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.send.EqslSendService;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.cardbuild.CardBuildService;
import com.bi1kbu.qsl.importlog.ImportService;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.papermail.PaperMailNotice;
import com.bi1kbu.qsl.papermail.PaperMailOperations;
import com.bi1kbu.qsl.printing.PrintConfiguration;
import com.bi1kbu.qsl.printing.PrintTemplateBinding;
import com.bi1kbu.qsl.teammail.TeamMailOperations;
import com.bi1kbu.qsl.teammail.TeamMailMessage;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.invitation.InvitationAccountLifecycle;
import com.bi1kbu.qsl.invitation.InvitationRevocationCommand;
import com.bi1kbu.qsl.security.QslDefaultRoles;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import run.halo.app.core.extension.Plugin;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.extension.SchemeManager;
import run.halo.app.plugin.PluginContext;

class QslPluginLifecycleTest {
    @Test
    void teamMailTimesKeepChronologicalOrderAcrossFractionalPrecisions() {
        var chronological = List.of("2026-12-07T01:00:00Z", "2026-12-07T01:00:00.100Z",
            "2026-12-07T01:00:00.100001Z", "2026-12-07T01:00:00.200Z");
        var keys = chronological.stream().map(java.time.Instant::parse).map(QslPlugin::teamMailTimeIndex).toList();
        assertThat(keys.stream().sorted().toList()).isEqualTo(keys);
    }

    private final ExtensionClient client = mock(ExtensionClient.class);
    private final SchemeManager schemes = mock(SchemeManager.class);
    private final CardOperations cards = mock(CardOperations.class);
    private final EqslOperations eqsl = mock(EqslOperations.class);
    private final PaperMailOperations paperMail = mock(PaperMailOperations.class);
    private final TeamMailOperations teamMail = mock(TeamMailOperations.class);
    private final EqslSendService eqslSends = mock(EqslSendService.class);
    private final InvitationAccountLifecycle invitationAccounts = mock(InvitationAccountLifecycle.class);
    private final ReferenceOperations referenceOperations = mock(ReferenceOperations.class);
    private final QsoOperations qsos = mock(QsoOperations.class);
    private final ApplicationOperations applications = mock(ApplicationOperations.class);
    private final ApplicationDeadlineService deadlines = mock(ApplicationDeadlineService.class);
    private final ApplicationFulfilmentService fulfilment = mock(ApplicationFulfilmentService.class);
    private final BackupService backups = mock(BackupService.class);
    private final V2MigrationService migrations = mock(V2MigrationService.class);
    private final com.bi1kbu.qsl.telemetry.TelemetryOperations telemetry = mock(com.bi1kbu.qsl.telemetry.TelemetryOperations.class);
    private final com.bi1kbu.qsl.telemetry.TelemetryScheduler telemetryScheduler = mock(com.bi1kbu.qsl.telemetry.TelemetryScheduler.class);
    private final QslPlugin plugin = plugin(schemes);

    private QslPlugin plugin(SchemeManager registry) {
        return new QslPlugin(mock(PluginContext.class), registry, client, cards,
            mock(CallsignOperations.class), qsos, referenceOperations, mock(ImportService.class),
            mock(FillService.class), mock(CardBuildService.class), mock(ReceivedOperations.class),
            mock(AuditRetentionService.class), backups, migrations, applications, deadlines, fulfilment,
            mock(ApplicationEmailVerification.class), mock(ApplicationPublicRateLimits.class), eqsl, eqslSends, invitationAccounts,
            mock(QslDefaultRoles.class), paperMail, teamMail, telemetry, telemetryScheduler);
    }

    @Test
    void refusesEnabledOrStillStoppingLegacyPluginBeforeRegisteringAnything() {
        var peer = new Plugin();
        peer.setSpec(new Plugin.PluginSpec());
        peer.setStatus(new Plugin.PluginStatus());
        when(client.fetch(Plugin.class, "qsl-management")).thenReturn(Optional.of(peer));
        peer.getSpec().setEnabled(true);
        peer.getStatus().setPhase(Plugin.Phase.DISABLED);
        assertThatThrownBy(plugin::start).hasMessageContaining("qsl-management");
        peer.getSpec().setEnabled(false);
        peer.getStatus().setPhase(Plugin.Phase.DISABLING);
        assertThatThrownBy(plugin::start).hasMessageContaining("qsl-management");
        verifyNoInteractions(schemes, backups, migrations);
        peer.getStatus().setPhase(Plugin.Phase.DISABLED);
        assertThatCode(plugin::start).doesNotThrowAnyException();
    }

    @Test
    void telemetryStartsAfterMaintenanceAndStopsBeforeItsStorageIsUnavailable() {
        plugin.start();
        plugin.stop();
        var order = inOrder(schemes, backups, telemetry, telemetryScheduler);
        order.verify(schemes).register(com.bi1kbu.qsl.telemetry.TelemetrySettings.class);
        order.verify(backups).start();
        order.verify(telemetry).indexesReady();
        order.verify(telemetryScheduler).start();
        order.verify(telemetry).indexesStopped();
        order.verify(telemetryScheduler).stop();
        order.verify(backups).stop();
        order.verify(schemes).fetch(GroupVersionKind.fromExtension(com.bi1kbu.qsl.telemetry.TelemetrySettings.class));
    }

    @Test
    void applicationWorkersStartOnlyAfterTheirSchemesMaintenanceAndIndexesAreReady() {
        plugin.start();

        var order = inOrder(schemes, backups, migrations, cards, qsos, applications, deadlines, fulfilment);
        order.verify(schemes).register(eq(CardApplication.class), any());
        order.verify(backups).start();
        order.verify(migrations).start();
        order.verify(cards).indexesReady();
        order.verify(qsos).indexesReady();
        order.verify(applications).indexesReady();
        order.verify(deadlines).start();
        order.verify(fulfilment).start();
    }

    @Test
    void printConfigurationsAreAvailableThroughoutBackupAndRestore() {
        plugin.start();
        plugin.stop();

        var order = inOrder(schemes, backups);
        order.verify(schemes).register(eq(PrintConfiguration.class), any());
        order.verify(schemes).register(eq(PrintTemplateBinding.class), any());
        order.verify(backups).start();
        order.verify(backups).stop();
        order.verify(schemes).fetch(GroupVersionKind.fromExtension(PrintTemplateBinding.class));
        order.verify(schemes).fetch(GroupVersionKind.fromExtension(PrintConfiguration.class));
    }

    @Test
    void electronicTemplatesAreRegisteredBeforeWritesAndStoppedWithoutDeletingData() {
        plugin.start();
        plugin.stop();

        var order = inOrder(schemes, backups, migrations, eqsl);
        order.verify(schemes).register(eq(EqslTemplate.class), any());
        order.verify(backups).start();
        order.verify(migrations).start();
        order.verify(eqsl).indexesReady();
        order.verify(eqsl).indexesStopped();
        order.verify(schemes).fetch(GroupVersionKind.fromExtension(EqslTemplate.class));
    }

    @Test
    void paperMailRegistersBeforeWritesAndStopsWithoutDeletingHistory() {
        plugin.start();
        plugin.stop();

        var order = inOrder(schemes, backups, migrations, paperMail);
        order.verify(schemes).register(eq(PaperMailNotice.class), any());
        order.verify(backups).start();
        order.verify(migrations).start();
        order.verify(paperMail).indexesReady();
        order.verify(paperMail).indexesStopped();
        order.verify(schemes).fetch(GroupVersionKind.fromExtension(PaperMailNotice.class));
    }

    @Test
    void teamMailRequiresReadyStorageAndStopsBeforeHistoryIsUnregistered() {
        plugin.start();
        plugin.stop();

        var order = inOrder(schemes, backups, migrations, teamMail);
        order.verify(schemes).register(eq(TeamMailMessage.class), any());
        order.verify(backups).start();
        order.verify(migrations).start();
        order.verify(teamMail).indexesReady();
        order.verify(teamMail).indexesStopped();
        order.verify(schemes).fetch(GroupVersionKind.fromExtension(TeamMailMessage.class));
    }

    @Test
    void electronicSenderStartsAfterMaintenanceAndStopsBeforeItsStorageIsUnavailable() {
        plugin.start();
        plugin.stop();

        var order = inOrder(schemes, backups, migrations, eqsl, qsos, eqslSends);
        order.verify(schemes).register(eq(EqslSendTask.class), any());
        order.verify(backups).start();
        order.verify(migrations).start();
        order.verify(eqsl).indexesReady();
        order.verify(qsos).indexesReady();
        order.verify(eqslSends).start();
        order.verify(eqslSends).stop();
        order.verify(backups).stop();
        order.verify(eqsl).indexesStopped();
        order.verify(schemes).fetch(GroupVersionKind.fromExtension(EqslSendTask.class));
    }

    @Test
    void applicationWorkersStopBeforeIndexesAndSchemesAreRemoved() {
        plugin.stop();

        var order = inOrder(deadlines, fulfilment, migrations, backups, cards, qsos, applications, schemes);
        order.verify(deadlines).stop();
        order.verify(fulfilment).stop();
        order.verify(migrations).stop();
        order.verify(backups).stop();
        order.verify(cards).indexesStopped();
        order.verify(qsos).indexesStopped();
        order.verify(applications).indexesStopped();
        order.verify(schemes).fetch(GroupVersionKind.fromExtension(CardApplication.class));
    }

    @Test
    void accountRevocationStartsAfterReferenceIndexesAndStopsBeforeStorageGoesAway() {
        plugin.start();
        plugin.stop();

        var order = inOrder(schemes, backups, migrations, referenceOperations, invitationAccounts);
        order.verify(schemes).register(eq(InvitationRevocationCommand.class), any());
        order.verify(backups).start();
        order.verify(migrations).start();
        order.verify(referenceOperations).indexesReady();
        order.verify(invitationAccounts).start();
        order.verify(invitationAccounts).stop();
        order.verify(backups).stop();
        order.verify(referenceOperations).indexesStopped();
        order.verify(schemes).fetch(GroupVersionKind.fromExtension(InvitationRevocationCommand.class));
    }

    @Test
    void interruptedStartCanStopAllRegisteredSchemesAndStopAgain() {
        var registry = new PartlyRegisteredSchemes();
        var interrupted = plugin(registry);

        assertThatThrownBy(interrupted::start).hasMessage("Index initialization was interrupted");
        assertThat(registry.schemes()).extracting(Scheme::type)
            .contains(BackupJob.class, CardApplication.class)
            .doesNotContain(Parcel.class);

        assertThatCode(interrupted::stop).doesNotThrowAnyException();
        assertThat(registry.schemes()).isEmpty();
        assertThatCode(interrupted::stop).doesNotThrowAnyException();
    }

    private static final class PartlyRegisteredSchemes implements SchemeManager {
        private final List<Scheme> registered = new ArrayList<>();

        @Override
        public <E extends Extension> void register(Class<E> type, Consumer<IndexSpecs<E>> indexes) {
            if (type == Qso.class) {
                throw new IllegalStateException("Index initialization was interrupted", new InterruptedException());
            }
            registered.add(Scheme.buildFromType(type));
        }

        @Override
        public void unregister(Scheme scheme) {
            registered.remove(scheme);
        }

        @Override
        public List<Scheme> schemes() {
            return List.copyOf(registered);
        }
    }
}
