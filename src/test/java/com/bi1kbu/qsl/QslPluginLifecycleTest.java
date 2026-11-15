package com.bi1kbu.qsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;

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
import com.bi1kbu.qsl.cardbuild.CardBuildService;
import com.bi1kbu.qsl.importlog.ImportService;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.extension.SchemeManager;
import run.halo.app.plugin.PluginContext;

class QslPluginLifecycleTest {
    private final SchemeManager schemes = mock(SchemeManager.class);
    private final CardOperations cards = mock(CardOperations.class);
    private final QsoOperations qsos = mock(QsoOperations.class);
    private final ApplicationOperations applications = mock(ApplicationOperations.class);
    private final ApplicationDeadlineService deadlines = mock(ApplicationDeadlineService.class);
    private final ApplicationFulfilmentService fulfilment = mock(ApplicationFulfilmentService.class);
    private final BackupService backups = mock(BackupService.class);
    private final V2MigrationService migrations = mock(V2MigrationService.class);
    private final QslPlugin plugin = plugin(schemes);

    private QslPlugin plugin(SchemeManager registry) {
        return new QslPlugin(mock(PluginContext.class), registry, cards,
            mock(CallsignOperations.class), qsos, mock(ReferenceOperations.class), mock(ImportService.class),
            mock(FillService.class), mock(CardBuildService.class), mock(ReceivedOperations.class),
            mock(AuditRetentionService.class), backups, migrations, applications, deadlines, fulfilment,
            mock(ApplicationEmailVerification.class), mock(ApplicationPublicRateLimits.class));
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
