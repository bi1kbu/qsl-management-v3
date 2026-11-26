package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.BackupInventory;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.security.AccessControl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

/** Detached in-memory Extension storage exercises real archival/writer orchestration, not Halo platform behavior. */
@Timeout(10)
class V2MigrationServiceTest {
    private static final Instant ACCOUNT = Instant.parse("2020-01-01T00:00:00Z");
    private static final AccessControl.Actor ADMIN = new AccessControl.Actor("admin", true, true, true);
    private static final AccessControl.Actor OTHER = new AccessControl.Actor("other", true, true, true);

    @Test
    void previewArchivesSourceAndSafeSummaryThenWritesOneOwnedGraphBeforeUnlocking() throws Exception {
        try (var f = new Fixture()) {
            f.raw.set(0, source("StationProfile", "station", Map.of("myCallSign", " bi1old ")));
            String id = f.preview();
            var detail = f.service.detail(ADMIN, id).block();
            assertThat(detail.job().stage()).isEqualTo(V2MigrationJob.Stage.REVIEW);
            assertThat(detail.preview().sourceQsoCallsign()).isEqualTo("BI1OLD");
            assertThat(JsonUtils.objectToJson(detail)).contains("\"sourceQsoCallsign\":\"BI1OLD\"");
            assertThat(f.business()).isEmpty();
            assertThat(f.rows("V2MigrationSourceRecord")).hasSize(f.raw.size());
            assertThat(detail.receivedInfo().get("R0002-20260102"))
                .isEqualTo(new V2MigrationService.ReceivedInfo("R-000002", "BG1TST", "2026-01-02"));
            assertThat(JsonUtils.objectToJson(detail)).doesNotContain("never-expose-password");
            f.auditCheck = event -> {
                assertThat(f.maintenance.isMaintaining()).isTrue();
                assertThat(f.business()).hasSize(7);
                var writingFinished = f.service.detail(ADMIN, id).block().job();
                assertThat(writingFinished.state()).isEqualTo(V2MigrationJob.State.RUNNING);
                assertThat(writingFinished.stage()).isEqualTo(V2MigrationJob.Stage.AUDIT);
                assertThat(writingFinished.completed()).isEqualTo(writingFinished.total());
            };

            var input = f.input(id);
            assertThat(input.confirmedQsoStationCallsign()).isEqualTo("BI1OLD");
            f.service.confirm(ADMIN, id, input).block();
            f.awaitState(id, V2MigrationJob.State.COMPLETED);

            assertThat(f.maintenance.isMaintaining()).isFalse();
            var completed = f.service.list(ADMIN).block().jobs().getFirst();
            assertThat(completed.completed()).isEqualTo(7);
            assertThat(completed.stage()).isEqualTo(V2MigrationJob.Stage.COMPLETE);
            var instance = JsonUtils.mapper().convertValue(f.rows("CallsignInstance").getFirst(), CallsignInstance.class);
            assertThat(instance.getSpec().callsign()).isEqualTo("BI1OWN");
            assertThat(f.rows("Qso").getFirst().at("/spec/fields/stationCallsign").asText()).isEqualTo("BI1OLD");
            assertThat(f.rows("Qso").getFirst().at("/spec/fields/band").asText()).isEqualTo("20m");
            assertThat(f.rows("Card").getFirst().at("/spec/qsoSnapshots/0/fields/stationCallsign").asText()).isEqualTo("BI1OLD");
            assertThat(f.rows("Card").getFirst().at("/spec/qsoSnapshots/0/fields/band").asText()).isEqualTo("20m");
            assertThat(f.job(id).getChoices().confirmedQsoStationCallsign()).isEqualTo("BI1OLD");
            assertThat(instance.getSpec().ownerUsername()).isEqualTo("admin");
            assertThat(instance.getSpec().ownerAccountCreatedAt()).isEqualTo(ACCOUNT);
            assertThat(instance.getSpec().createdAt()).isEqualTo(f.job(id).getChoices().confirmedAt());
            assertThat(f.job(id).getSpec().browserTimeZone()).isEqualTo("UTC");
            assertThat(f.job(id).getSpec().serverTimeZone()).isEqualTo("Asia/Shanghai");
            assertThat(f.auditEvents).hasSize(1);
            assertThat(f.rows("CardApplicationNotification")).isEmpty();
            assertThat(f.rows("ApplicationPublicSettings")).isEmpty();
            f.restart();
            assertThat(f.maintenance.isMaintaining()).isFalse();
        }
    }

    @Test
    void acceptingAnOlderReadyDraftWithNoStationCallsignFreezesTheOldStationProfileValue() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            var input = f.input(id);
            f.storage.get("V2MigrationJob/" + id).withObject("draft").withObject("values")
                .remove("confirmedQsoStationCallsign");
            var oldInput = new V2MigrationService.ConfirmInput(input.version(), input.callsign(),
                null, input.designs(), input.receivedLinks(), true);

            f.service.confirm(ADMIN, id, oldInput).block();
            f.awaitState(id, V2MigrationJob.State.COMPLETED);

            assertThat(f.job(id).getChoices().confirmedQsoStationCallsign()).isEqualTo("BI1OWN");
            assertThat(f.rows("Qso").getFirst().at("/spec/fields/stationCallsign").asText()).isEqualTo("BI1OWN");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"list", "detail", "preview", "draft", "confirm", "resume"})
    void everyPublicEntryRequiresSuperuser(String operation) {
        try (var f = new Fixture()) {
            var actor = new AccessControl.Actor("operator", false, false, true);
            Mono<?> call = switch (operation) {
                case "list" -> f.service.list(actor);
                case "detail" -> f.service.detail(actor, "anything");
                case "preview" -> f.service.preview(actor, new V2MigrationService.PreviewInput("UTC", "UTC"));
                case "draft" -> f.service.saveDraft(actor, "anything", null);
                case "confirm" -> f.service.confirm(actor, "anything", null);
                default -> f.service.resume(actor, "anything", 1L);
            };
            assertThatThrownBy(call::block).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
            assertThat(f.rows("V2MigrationJob")).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-a-zone"})
    void explicitValidTimeZonesAreRequiredBeforeCreatingPreview(String zone) {
        try (var f = new Fixture()) {
            assertThatThrownBy(() -> f.service.preview(ADMIN, new V2MigrationService.PreviewInput(zone, "UTC")).block())
                .isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> f.service.preview(ADMIN, new V2MigrationService.PreviewInput("UTC", zone)).block())
                .isInstanceOf(ResponseStatusException.class);
            assertThat(f.rows("V2MigrationJob")).isEmpty();
        }
    }

    @Test
    void staleVersionAnotherConfirmerAndMissingSnapshotConsentCannotStartBusiness() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            var valid = f.input(id);
            assertThatThrownBy(() -> f.service.confirm(OTHER, id, valid).block()).hasMessageContaining("原超级管理员");
            var stale = new V2MigrationService.ConfirmInput(valid.version() - 1, valid.callsign(),
                valid.confirmedQsoStationCallsign(), valid.designs(), valid.receivedLinks(), true);
            assertThatThrownBy(() -> f.service.confirm(ADMIN, id, stale).block()).hasMessageContaining("已变化");
            var unconfirmed = new V2MigrationService.ConfirmInput(valid.version(), valid.callsign(),
                valid.confirmedQsoStationCallsign(), valid.designs(), valid.receivedLinks(), false);
            assertThatThrownBy(() -> f.service.confirm(ADMIN, id, unconfirmed).block()).hasMessageContaining("卡面快照");
            assertThat(f.job(id).getState()).isEqualTo(V2MigrationJob.State.READY);
            assertThat(f.maintenance.isMaintaining()).isTrue();
            assertThat(f.business()).isEmpty();
        }
    }

    @Test
    void savedReviewSurvivesRestartWithReconciledStockWithoutCreatingBusinessOrConfirmingThePlan() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.step(id, V2MigrationReview.Step.SCOPE, f.values());
            f.step(id, V2MigrationReview.Step.TARGET, f.values());
            var values = f.values();
            var counted = new V2MigrationReview.Values(values.callsign(), values.confirmedQsoStationCallsign(),
                Map.of("design", new V2MigrationTargets.DesignChoice(new CardDesign.Usages(true, true, true), 0L, 1)),
                values.receivedLinks(), true, true);
            var saved = f.step(id, V2MigrationReview.Step.DESIGNS, counted);
            assertThat(saved.reviewedStock().get("design").targetTotal()).isEqualTo(1L);
            assertThat(saved.reviewedStock().get("design").availableCards()).isZero();
            assertThat(saved.draft().nextStep()).isEqualTo(V2MigrationReview.Step.LINKS);
            assertThat(f.job(id).getChoices()).isNull();
            assertThat(f.job(id).getTargets()).isNull();
            assertThat(f.business()).isEmpty();
            assertThat(f.auditEvents).isEmpty();

            f.restart();

            var restored = f.service.detail(ADMIN, id).block();
            assertThat(restored.draft()).isEqualTo(saved.draft());
            assertThat(restored.reviewedStock()).isEqualTo(saved.reviewedStock());
            assertThat(restored.job().state()).isEqualTo(V2MigrationJob.State.READY);
            assertThat(f.maintenance.isMaintaining()).isTrue();
            assertThat(f.business()).isEmpty();
        }
    }

    @Test
    void draftsRequireOriginalAccountIdentityCurrentVersionAndOrderedReview() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            var input = new V2MigrationService.DraftInput(f.job(id).getMetadata().getVersion(),
                V2MigrationReview.Step.SCOPE, f.values());
            assertThatThrownBy(() -> f.service.saveDraft(OTHER, id, input).block()).hasMessageContaining("原超级管理员");
            f.user.getMetadata().setCreationTimestamp(ACCOUNT.plusSeconds(1));
            assertThatThrownBy(() -> f.service.saveDraft(ADMIN, id, input).block()).hasMessageContaining("原执行超管");
            f.user.getMetadata().setCreationTimestamp(ACCOUNT);
            assertThatThrownBy(() -> f.step(id, V2MigrationReview.Step.TARGET, f.values())).hasMessageContaining("前面的核对步骤");
            assertThat(f.job(id).getDraft()).isNull();
            f.step(id, V2MigrationReview.Step.SCOPE, f.values());
            assertThatThrownBy(() -> f.service.saveDraft(ADMIN, id, input).block()).hasMessageContaining("已变化");
            assertThat(f.job(id).getDraft().confirmedSteps()).containsExactly(V2MigrationReview.Step.SCOPE);
            assertThat(f.business()).isEmpty();
        }
    }

    @Test
    void confirmationCannotBypassSavedStepsOrReplaceTheirValues() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            var values = f.values();
            var unsaved = new V2MigrationService.ConfirmInput(f.job(id).getMetadata().getVersion(), values.callsign(),
                values.confirmedQsoStationCallsign(), values.designs(), values.receivedLinks(), true);
            assertThatThrownBy(() -> f.service.confirm(ADMIN, id, unsaved).block()).hasMessageContaining("逐步保存");
            var saved = f.input(id);
            var changed = new V2MigrationService.ConfirmInput(saved.version(), "BI2OTHER", saved.confirmedQsoStationCallsign(),
                saved.designs(), saved.receivedLinks(), true);
            assertThatThrownBy(() -> f.service.confirm(ADMIN, id, changed).block()).hasMessageContaining("已保存的核对草稿不同");
            assertThat(f.job(id).getChoices()).isNull();
            assertThat(f.business()).isEmpty();
        }
    }

    @Test
    void lostDraftAcknowledgementCanBeReadBackWithoutStartingOrRepeatingMigration() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.afterUpdate = value -> {
                if (value instanceof V2MigrationJob job && job.getDraft() != null) {
                    throw new IllegalStateException("acknowledgement lost");
                }
            };
            assertThatThrownBy(() -> f.step(id, V2MigrationReview.Step.SCOPE, f.values())).hasMessageContaining("acknowledgement lost");
            f.afterUpdate = ignored -> { };
            var restored = f.service.detail(ADMIN, id).block();
            assertThat(restored.draft().confirmedSteps()).containsExactly(V2MigrationReview.Step.SCOPE);
            assertThat(restored.draft().nextStep()).isEqualTo(V2MigrationReview.Step.TARGET);
            assertThat(f.job(id).getState()).isEqualTo(V2MigrationJob.State.READY);
            assertThat(f.job(id).getChoices()).isNull();
            assertThat(f.business()).isEmpty();
            f.step(id, V2MigrationReview.Step.TARGET, f.values());
        }
    }

    @Test
    void freshPreviewHasNoReviewChoicesOrCompletedStepsFromAnEarlierPreview() throws Exception {
        try (var f = new Fixture()) {
            String first = f.preview();
            f.input(first);
            String second = f.service.preview(ADMIN, new V2MigrationService.PreviewInput("Asia/Tokyo", "UTC")).block().id();
            f.awaitState(second, V2MigrationJob.State.READY);
            assertThat(f.job(first).getDraft().confirmedSteps()).hasSize(5);
            assertThat(f.job(second).getDraft()).isNull();
            assertThat(f.job(second).getSpec().serverTimeZone()).isEqualTo("UTC");
            assertThat(f.job(second).getSpec().browserTimeZone()).isEqualTo("Asia/Tokyo");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PREVIEWING", "RUNNING", "PAUSED", "COMPLETED", "FAILED"})
    void onlyReadyTasksAcceptReviewDraftWrites(String state) throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            var job = f.job(id);
            job.setState(V2MigrationJob.State.valueOf(state));
            f.storage.put("V2MigrationJob/" + id, JsonUtils.mapper().valueToTree(job));
            assertThatThrownBy(() -> f.step(id, V2MigrationReview.Step.SCOPE, f.values())).hasMessageContaining("不可保存核对草稿");
            assertThat(f.job(id).getDraft()).isNull();
            assertThat(f.business()).isEmpty();
        }
    }

    @Test
    void changedSourcePausesBeforeInitializationAndNeverReleasesMaintenance() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.afterUpdate = value -> {
                if (value instanceof V2MigrationJob job && job.getState() == V2MigrationJob.State.RUNNING) {
                    f.raw.add(source("EquipmentCatalogEntry", "new-source", Map.of()));
                    f.afterUpdate = ignored -> { };
                }
            };
            f.service.confirm(ADMIN, id, f.input(id)).block();
            f.awaitState(id, V2MigrationJob.State.PAUSED);
            assertThat(f.job(id).isInitialized()).isFalse();
            assertThat(f.business()).isEmpty();
            assertThat(f.maintenance.isMaintaining()).isTrue();
            assertThat(f.job(id).getReason()).contains("执行前校验").doesNotContain("new-source");
            var fixed = f.job(id).getChoices();
            f.raw.removeLast();
            f.service.resume(OTHER, id, f.job(id).getMetadata().getVersion()).block();
            f.awaitState(id, V2MigrationJob.State.COMPLETED);
            assertThat(f.job(id).getChoices()).isEqualTo(fixed);
        }
    }

    @Test
    void partialBusinessWriteResumesAfterRestartWithoutEmptyCheckOrDuplicateCreation() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.afterCreate = value -> {
                if (value instanceof CallsignInstance) { throw new IllegalStateException("unknown write secret-address"); }
            };
            f.service.confirm(ADMIN, id, f.input(id)).block();
            f.awaitState(id, V2MigrationJob.State.PAUSED);
            var fixed = f.job(id).getChoices();
            assertThat(f.business()).hasSize(1);
            assertThat(f.emptyChecks.get()).isEqualTo(2);
            assertThat(f.job(id).getReason()).contains("业务写入").doesNotContain("secret-address");
            f.afterCreate = value -> { };
            f.restart();
            assertThat(f.maintenance.isMaintaining()).isTrue();
            assertThat(f.job(id).getState()).isEqualTo(V2MigrationJob.State.PAUSED);
            assertThat(f.business()).hasSize(1);

            f.service.resume(OTHER, id, f.job(id).getMetadata().getVersion()).block();
            f.awaitState(id, V2MigrationJob.State.COMPLETED);

            assertThat(f.emptyChecks.get()).isEqualTo(2);
            assertThat(f.businessCreates.get()).isEqualTo(7);
            assertThat(f.job(id).getChoices()).isEqualTo(fixed);
            assertThat(f.maintenance.isMaintaining()).isFalse();
        }
    }

    @Test
    void partialManifestPreparationResumesFromTheSameFixedPlan() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.afterCreate = value -> {
                if (value instanceof V2MigrationItem item && item.getSpec().ordinal() == 1) {
                    throw new IllegalStateException("unknown item create");
                }
            };
            f.service.confirm(ADMIN, id, f.input(id)).block();
            f.awaitState(id, V2MigrationJob.State.PAUSED);
            assertThat(f.job(id).isInitialized()).isTrue();
            assertThat(f.job(id).getTargets()).isNull();
            assertThat(f.rows("V2MigrationItem")).hasSize(1);
            assertThat(f.business()).isEmpty();
            var expected = f.rows("V2MigrationItem").getFirst().path("spec").path("expectedJson").asText();
            f.afterCreate = value -> { };
            f.restart();
            f.service.resume(OTHER, id, f.job(id).getMetadata().getVersion()).block();
            f.awaitState(id, V2MigrationJob.State.COMPLETED);
            assertThat(f.rows("V2MigrationItem")).hasSize(7)
                .anySatisfy(item -> assertThat(item.path("spec").path("expectedJson").asText()).isEqualTo(expected));
            assertThat(f.emptyChecks.get()).isEqualTo(2);
        }
    }

    @Test
    void resumedWrittenTargetsAreRecheckedAndChangedObjectsAreNeverOverwritten() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.afterCreate = value -> {
                if ("Activity".equals(value.getKind())) { throw new IllegalStateException("pause"); }
            };
            f.service.confirm(ADMIN, id, f.input(id)).block();
            f.awaitState(id, V2MigrationJob.State.PAUSED);
            var instance = f.rows("CallsignInstance").getFirst();
            instance.withObject("spec").put("callsign", "CHANGED");
            f.storage.put("CallsignInstance/" + instance.path("metadata").path("name").asText(), instance);
            f.afterCreate = value -> { };

            f.service.resume(OTHER, id, f.job(id).getMetadata().getVersion()).block();
            f.awaitState(id, V2MigrationJob.State.PAUSED);

            assertThat(f.business()).hasSize(2);
            assertThat(f.rows("CallsignInstance").getFirst().path("spec").path("callsign").asText()).isEqualTo("CHANGED");
            assertThat(f.maintenance.isMaintaining()).isTrue();
        }
    }

    @Test
    void originalAccountRecreationOrLostPermissionPreventsAnotherAdminFromResuming() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.auditCheck = event -> { throw new IllegalStateException("audit interrupted"); };
            f.service.confirm(ADMIN, id, f.input(id)).block();
            f.awaitState(id, V2MigrationJob.State.PAUSED);
            f.user.getMetadata().setCreationTimestamp(ACCOUNT.plusSeconds(1));
            assertThatThrownBy(() -> f.service.resume(OTHER, id, f.job(id).getMetadata().getVersion()).block())
                .hasMessageContaining("原执行超管");
            f.user.getMetadata().setCreationTimestamp(ACCOUNT);
            when(f.access.actorFor("admin")).thenReturn(Mono.just(new AccessControl.Actor("admin", false, false, false)));
            assertThatThrownBy(() -> f.service.resume(OTHER, id, f.job(id).getMetadata().getVersion()).block())
                .hasMessageContaining("原执行超管");
            assertThat(f.maintenance.isMaintaining()).isTrue();
        }
    }

    @Test
    void failedCompletionAuditKeepsHoldAndResumeUsesTheSameEventAndTargets() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.auditCheck = event -> { throw new IllegalStateException("audit storage unavailable"); };
            f.service.confirm(ADMIN, id, f.input(id)).block();
            f.awaitState(id, V2MigrationJob.State.PAUSED);
            var paused = f.service.detail(ADMIN, id).block().job();
            assertThat(paused.state()).isEqualTo(V2MigrationJob.State.PAUSED);
            assertThat(paused.stage()).isEqualTo(V2MigrationJob.Stage.AUDIT);
            assertThat(paused.completed()).isEqualTo(paused.total());
            assertThat(f.job(id).getReason()).contains("完成审计");
            assertThat(f.maintenance.isMaintaining()).isTrue();
            assertThat(f.business()).hasSize(7);
            f.auditCheck = event -> { };
            f.service.resume(OTHER, id, f.job(id).getMetadata().getVersion()).block();
            f.awaitState(id, V2MigrationJob.State.COMPLETED);
            assertThat(f.businessCreates.get()).isEqualTo(7);
            assertThat(f.auditEvents).hasSize(2);
            assertThat(f.auditEvents.get(1)).isEqualTo(f.auditEvents.getFirst());
        }
    }

    @Test
    void unknownConfirmationSaveOutcomeHoldsBusinessAndRestartsIntoManualResume() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.afterUpdate = value -> {
                if (value instanceof V2MigrationJob job && job.getState() == V2MigrationJob.State.RUNNING) {
                    throw new IllegalStateException("lost acknowledgement");
                }
            };
            assertThatThrownBy(() -> f.service.confirm(ADMIN, id, f.input(id)).block()).hasMessageContaining("写入结果待核对");
            assertThat(f.business()).isEmpty();
            assertThat(f.maintenance.isMaintaining()).isTrue();
            f.afterUpdate = value -> { };
            f.restart();
            assertThat(f.job(id).getState()).isEqualTo(V2MigrationJob.State.PAUSED);
            f.service.resume(OTHER, id, f.job(id).getMetadata().getVersion()).block();
            f.awaitState(id, V2MigrationJob.State.COMPLETED);
        }
    }

    @Test
    void definiteConfirmationVersionConflictReleasesAdmissionButKeepsTheSourceMaintenanceHold() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.beforeUpdate = value -> {
                if (value instanceof V2MigrationJob job && job.getState() == V2MigrationJob.State.RUNNING) {
                    throw new OptimisticLockingFailureException("version conflict");
                }
            };
            assertThatThrownBy(() -> f.service.confirm(ADMIN, id, f.input(id)).block())
                .isInstanceOf(OptimisticLockingFailureException.class);
            assertThat(f.job(id).getState()).isEqualTo(V2MigrationJob.State.READY);
            assertThat(f.maintenance.isMaintaining()).isTrue();
            try (var ticket = f.maintenance.resumeTask(V2MigrationService.MAINTENANCE_OWNER)) {
                assertThat(f.business()).isEmpty();
            }
        }
    }

    @Test
    void maintenanceDrainsExistingBusinessBeforeEmptyCheckAndFirstWrite() throws Exception {
        try (var f = new Fixture(false)) {
            f.raw.addAll(sources());
            String id = f.preview();
            var pending = Sinks.<String>one();
            f.maintenance.run(pending::asMono).subscribe();
            f.service.confirm(ADMIN, id, f.input(id)).block();
            await(() -> f.maintenance.isMaintaining());
            assertThat(f.emptyChecks.get()).isEqualTo(1);
            assertThat(f.business()).isEmpty();
            assertThatThrownBy(() -> f.maintenance.reserveTask("backup")).isInstanceOf(ResponseStatusException.class);
            pending.tryEmitValue("done");
            f.awaitState(id, V2MigrationJob.State.COMPLETED);
            assertThat(f.emptyChecks.get()).isEqualTo(2);
        }
    }

    @Test
    void unfinishedPreviewBecomesFailedAtRestartWithoutOpeningAConfirmedTask() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            var job = f.job(id);
            job.setState(V2MigrationJob.State.PREVIEWING);
            f.storage.put("V2MigrationJob/" + id, JsonUtils.mapper().valueToTree(job));
            f.restart();
            assertThat(f.job(id).getState()).isEqualTo(V2MigrationJob.State.FAILED);
            assertThat(f.business()).isEmpty();
            assertThat(f.maintenance.isMaintaining()).isTrue();
        }
    }

    @Test
    void completionAcknowledgementLossUnlocksOnlyAfterDurableCompletedStateIsReadBack() throws Exception {
        try (var f = new Fixture()) {
            String id = f.preview();
            f.afterUpdate = value -> {
                if (value instanceof V2MigrationJob job && job.getState() == V2MigrationJob.State.COMPLETED) {
                    assertThat(f.maintenance.isMaintaining()).isTrue();
                    throw new IllegalStateException("completion acknowledgement lost");
                }
            };
            f.service.confirm(ADMIN, id, f.input(id)).block();
            f.awaitState(id, V2MigrationJob.State.COMPLETED);
            assertThat(f.maintenance.isMaintaining()).isFalse();
            assertThat(f.auditEvents).hasSize(1);
        }
    }

    @Test
    void freshInstallationWithoutOldSourcesKeepsNormalBusinessOpen() {
        try (var f = new Fixture(false)) {
            assertThat(f.maintenance.isMaintaining()).isFalse();
            assertThat(f.maintenance.run(() -> Mono.just("open")).block()).isEqualTo("open");
            assertThat(f.service.list(ADMIN).block().jobs()).isEmpty();
        }
    }

    @Test
    void oldSourcesHoldBusinessBeforeAnyJobAndFailedOrReadyPreviewsCanBeReplaced() throws Exception {
        try (var f = new Fixture()) {
            assertThat(f.maintenance.isMaintaining()).isTrue();
            assertThat(f.service.list(ADMIN).block().jobs()).isEmpty();
            assertThatThrownBy(() -> f.maintenance.run(() -> Mono.just("write")).block())
                .isInstanceOf(ResponseStatusException.class);
            when(f.attachments.capture(any())).thenThrow(new IllegalStateException("private-file-path"));
            String failed = f.service.preview(ADMIN, new V2MigrationService.PreviewInput("UTC", "UTC")).block().id();
            f.awaitState(failed, V2MigrationJob.State.FAILED);
            assertThat(f.job(failed).getReason()).contains("图片核验", "IllegalStateException")
                .doesNotContain("private-file-path");
            assertThat(f.maintenance.isMaintaining()).isTrue();
            doReturn(new V2MigrationAttachments.Snapshot(Map.of(), List.of())).when(f.attachments).capture(any());
            String ready = f.preview();
            String replacement = f.preview();
            assertThat(replacement).isNotEqualTo(ready);
            assertThat(f.job(ready).getState()).isEqualTo(V2MigrationJob.State.READY);
            assertThat(f.maintenance.isMaintaining()).isTrue();
            assertThat(f.business()).isEmpty();
        }
    }

    @Test
    void sourceChangesBeforeConfirmationRejectTheReviewAndAllowFreshPreview() throws Exception {
        try (var f = new Fixture()) {
            String original = f.preview();
            f.raw.set(0, source("StationProfile", "station", Map.of("myCallSign", "BI1NEW")));
            assertThatThrownBy(() -> f.service.confirm(ADMIN, original, f.input(original)).block())
                .hasMessageContaining("重新核对并预览").hasMessageContaining("SOURCE_CHANGED");
            assertThat(f.job(original).getState()).isEqualTo(V2MigrationJob.State.READY);
            String current = f.preview();
            assertThat(f.service.detail(ADMIN, current).block().preview().stationProfiles().getFirst().sourceCallsign())
                .isEqualTo("BI1NEW");
            assertThat(f.maintenance.isMaintaining()).isTrue();
            assertThat(f.business()).isEmpty();
        }
    }

    @Test
    void pausedConfirmedTaskCannotBeBypassedByAnotherReadyPreview() throws Exception {
        try (var f = new Fixture()) {
            String first = f.preview();
            String second = f.preview();
            f.afterCreate = value -> {
                if (value instanceof CallsignInstance) { throw new IllegalStateException("interrupt"); }
            };
            f.service.confirm(ADMIN, first, f.input(first)).block();
            f.awaitState(first, V2MigrationJob.State.PAUSED);
            assertThatThrownBy(() -> f.service.confirm(ADMIN, second, f.input(second)).block())
                .hasMessageContaining("已有确认的迁移任务");
            assertThatThrownBy(() -> f.service.preview(ADMIN, new V2MigrationService.PreviewInput("UTC", "UTC")).block())
                .hasMessageContaining("已有确认的迁移任务");
            assertThat(f.maintenance.isMaintaining()).isTrue();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Map<String, ObjectNode> storage = new ConcurrentHashMap<>();
        final List<Unstructured> raw = new CopyOnWriteArrayList<>(sources());
        final AccessControl access = mock(AccessControl.class);
        final AuditWriter audit = mock(AuditWriter.class);
        final QslMaintenance maintenance = new QslMaintenance();
        final V2SourceReader reader = mock(V2SourceReader.class);
        final V2MigrationAttachments attachments = mock(V2MigrationAttachments.class);
        final BackupInventory inventory = mock(BackupInventory.class);
        final User user = new User();
        final List<AuditEvent> auditEvents = new CopyOnWriteArrayList<>();
        final AtomicInteger businessCreates = new AtomicInteger();
        final AtomicInteger emptyChecks = new AtomicInteger();
        Consumer<Extension> afterCreate = value -> { };
        Consumer<Extension> beforeUpdate = value -> { };
        Consumer<Extension> afterUpdate = value -> { };
        Consumer<AuditEvent> auditCheck = value -> { };
        final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class, call -> {
            String method = call.getMethod().getName();
            if (method.equals("fetch")) {
                return Mono.defer(() -> {
                    Object type = call.getArgument(0);
                    String name = call.getArgument(1);
                    if (type == User.class) { return Mono.just(user); }
                    String kind = type instanceof Class<?> javaType ? javaType.getSimpleName() : ((GroupVersionKind) type).kind();
                    ObjectNode value = storage.get(kind + "/" + name);
                    if (value == null) { return Mono.empty(); }
                    if (type instanceof Class<?> javaType) { return Mono.just(JsonUtils.mapper().convertValue(value, javaType)); }
                    return Mono.just(new Unstructured(JsonUtils.mapper().convertValue(value,
                        new TypeReference<Map<String, Object>>() { })));
                });
            }
            if (method.equals("listAll")) {
                return Flux.defer(() -> {
                    Class<?> type = call.getArgument(0);
                    return Flux.fromIterable(rows(type.getSimpleName()).stream()
                        .map(value -> JsonUtils.mapper().convertValue(value, type)).toList());
                });
            }
            if (method.equals("create") || method.equals("update")) {
                return Mono.defer(() -> {
                    Extension input = call.getArgument(0);
                    String key = input.getKind() + "/" + input.getMetadata().getName();
                    boolean create = method.equals("create");
                    if (!create) { beforeUpdate.accept(input); }
                    var previous = storage.get(key);
                    if (create && previous != null) { return Mono.error(new IllegalStateException("duplicate extension")); }
                    if (!create && (previous == null || !Objects.equals(previous.path("metadata").path("version").longValue(),
                        input.getMetadata().getVersion()))) {
                        return Mono.error(new OptimisticLockingFailureException("metadata version changed"));
                    }
                    input.getMetadata().setVersion(create ? 1L : input.getMetadata().getVersion() + 1);
                    if (create) { input.getMetadata().setCreationTimestamp(Instant.now()); }
                    storage.put(key, JsonUtils.mapper().valueToTree(input));
                    if (create) {
                        if (!input.getKind().startsWith("V2Migration")) { businessCreates.incrementAndGet(); }
                        afterCreate.accept(input);
                    } else { afterUpdate.accept(input); }
                    return Mono.just(JsonUtils.mapper().convertValue(input, input.getClass()));
                });
            }
            return org.mockito.Answers.RETURNS_DEFAULTS.answer(call);
        });
        V2MigrationService service;

        Fixture() {
            this(true);
        }

        Fixture(boolean sourcesAtStartup) {
            if (!sourcesAtStartup) { raw.clear(); }
            user.setMetadata(RequestIdentity.metadata("admin"));
            user.getMetadata().setCreationTimestamp(ACCOUNT);
            user.setSpec(new User.UserSpec());
            when(access.actorFor(anyString())).thenReturn(Mono.just(ADMIN));
            when(reader.readAll()).thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(List.copyOf(raw))));
            when(attachments.capture(any())).thenReturn(new V2MigrationAttachments.Snapshot(Map.of(), List.of()));
            when(audit.append(any())).thenAnswer(call -> Mono.defer(() -> {
                AuditEvent event = call.getArgument(0);
                auditEvents.add(event);
                auditCheck.accept(event);
                return Mono.empty();
            }));
            doAnswer(call -> {
                emptyChecks.incrementAndGet();
                if (!business().isEmpty()) { throw new IllegalStateException("target not empty"); }
                return null;
            }).when(inventory).requireEmptyBusiness();
            start();
        }

        void start() {
            service = new V2MigrationService(client, access, audit, maintenance, reader,
                new V2MigrationSources(client), new V2MigrationWriter(client), attachments, inventory);
            service.start();
        }

        void restart() { service.stop(); start(); }

        String preview() throws Exception {
            String id = service.preview(ADMIN, new V2MigrationService.PreviewInput("UTC", "Asia/Shanghai")).block().id();
            awaitState(id, V2MigrationJob.State.READY);
            return id;
        }

        V2MigrationService.ConfirmInput input(String id) {
            for (var step : V2MigrationReview.Step.values()) {
                var draft = job(id).getDraft();
                if (draft == null || !draft.confirmedSteps().contains(step)) { step(id, step, values()); }
            }
            var values = job(id).getDraft().values();
            return new V2MigrationService.ConfirmInput(job(id).getMetadata().getVersion(), values.callsign(),
                values.confirmedQsoStationCallsign(), values.designs(), values.receivedLinks(), true);
        }

        V2MigrationReview.Values values() {
            return new V2MigrationReview.Values("BI1OWN", "BI1OWN/P",
                Map.of("design", new V2MigrationTargets.DesignChoice(new CardDesign.Usages(true, true, true), null, 1)),
                Map.of(), true, true);
        }

        V2MigrationService.Detail step(String id, V2MigrationReview.Step step, V2MigrationReview.Values values) {
            return service.saveDraft(ADMIN, id, new V2MigrationService.DraftInput(job(id).getMetadata().getVersion(), step, values)).block();
        }

        V2MigrationJob job(String id) {
            return JsonUtils.mapper().convertValue(storage.get("V2MigrationJob/" + id), V2MigrationJob.class);
        }

        List<ObjectNode> rows(String kind) {
            return storage.entrySet().stream().filter(entry -> entry.getKey().startsWith(kind + "/"))
                .sorted(Map.Entry.comparingByKey()).map(entry -> entry.getValue().deepCopy()).toList();
        }

        List<ObjectNode> business() {
            return storage.entrySet().stream().filter(entry -> !entry.getKey().startsWith("V2Migration"))
                .map(entry -> entry.getValue().deepCopy()).toList();
        }

        void awaitState(String id, V2MigrationJob.State state) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (job(id).getState() != state && System.nanoTime() < deadline) { Thread.sleep(5); }
            assertThat(job(id).getState()).as("Expected %s, reason: %s", state, job(id).getReason()).isEqualTo(state);
            // A durable transition precedes the worker's finally block that releases admission.
            await(() -> {
                try (var ticket = maintenance.resumeTask(V2MigrationService.MAINTENANCE_OWNER)) { return true; }
                catch (ResponseStatusException busy) { return false; }
            });
        }

        @Override public void close() { service.stop(); }
    }

    private static void await(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) { Thread.sleep(5); }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static List<Unstructured> sources() {
        return new ArrayList<>(List.of(
            source("StationProfile", "station", Map.of("myCallSign", "BI1OWN")),
            source("StationCard", "design", Map.of("cardVersion", "A", "availableInventory", 3)),
            source("QsoRecord", "qso", Map.of("sceneType", "QSO", "date", "2026-01-01", "time", "1234",
                "timezone", "UTC", "callSign", "BG1TST", "myRigMode", "SSB", "freq", "14.250")),
            source("CardRecord", "card", Map.of("cardType", "QSO", "sceneType", "QSO", "cardVersion", "A",
                "qsoRecordName", "qso", "callSign", "BG1TST", "cardIssued", true, "cardSent", false,
                "envelopePrinted", false, "receiptConfirmed", false)),
            source("ReceiveRecord", "R0002-20260102", Map.of("cardType", "QSO", "businessType", "QSO",
                "callSign", "BG1TST", "receivedDate", "2026-01-02", "outboundCardNames", "card")),
            source("SystemSetting", "settings", Map.of("receiveRecordSequence", 17, "qrzPassword", "never-expose-password"))));
    }

    private static Unstructured source(String kind, String name, Map<String, ?> spec) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", kind);
        data.put("metadata", Map.of("name", name, "creationTimestamp", "2026-01-01T00:00:00Z", "version", 1L));
        data.put("spec", spec);
        return new Unstructured(data);
    }
}
