package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.importlog.ImportEntry;
import com.bi1kbu.qsl.importlog.ImportReviewModels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class BackupRestorerTest {
    private static final Instant AT = Instant.parse("2026-01-01T00:00:00Z");
    @TempDir Path stage;
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final BackupFiles files = mock(BackupFiles.class);
    private final BackupInventory inventory = new BackupInventory(client, files);
    private final BackupRestorer restorer = new BackupRestorer(client, inventory, files);
    private final Map<String, Extension> stored = new HashMap<>();

    @BeforeEach
    void setup() {
        var policy = new Policy();
        var spec = new Policy.PolicySpec();
        spec.setTemplateName("local");
        policy.setSpec(spec);
        when(client.fetch(Policy.class, "policy")).thenReturn(Mono.just(policy));
        when(client.fetch(any(Class.class), any())).thenAnswer(call -> Mono.justOrEmpty(
            stored.get(((Class<?>) call.getArgument(0)).getSimpleName() + "/" + call.getArgument(1))));
        when(client.fetch(Policy.class, "policy")).thenReturn(Mono.just(policy));
        when(client.create(any(Extension.class))).thenAnswer(call -> {
            Extension input = call.getArgument(0);
            Extension saved = JsonUtils.mapper().convertValue(input, input.getClass());
            saved.getMetadata().setVersion(2L);
            stored.put(input.getClass().getSimpleName() + "/" + input.getMetadata().getName(), saved);
            return Mono.just(saved);
        });
    }

    @Test
    void oneRecreatedAccountDetachesWholePackageButHistoricalActorsAreNotBindings() throws Exception {
        var owner = instance();
        var grant = grant();
        var manifest = manifest(owner, grant);
        when(client.fetch(User.class, "owner")).thenReturn(Mono.just(user("owner", AT)));
        when(client.fetch(User.class, "operator")).thenReturn(Mono.just(user("operator", AT.plusSeconds(1))));

        var preview = restorer.preview(manifest, stage);
        assertThat(preview.detachAccounts()).isTrue();
        assertThat(preview.accounts()).extracting(BackupRestorer.AccountCheck::username)
            .containsExactly("owner", "operator");
        assertThat(preview.accounts()).extracting(BackupRestorer.AccountCheck::matches)
            .containsExactly(true, false);
        verify(client, never()).fetch(User.class, "historical-actor");

        var job = job("restore-one", true);
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        var restoredOwner = (CallsignInstance) stored.get("CallsignInstance/instance");
        var restoredGrant = (CallsignGrant) stored.get("CallsignGrant/grant");
        assertThat(restoredOwner.getSpec().ownerAccountCreatedAt()).isNull();
        assertThat(restoredOwner.getSpec().grantGeneration()).isEqualTo(4);
        assertThat(restoredGrant.getSpec().active()).isFalse();
        assertThat(restoredGrant.getSpec().roleRevision()).isEqualTo("original-role-revision");
        assertThat(restoredOwner.getSpec().createdBy()).isEqualTo("historical-actor");
    }

    @Test
    void matchingAccountsRemainBoundWithOriginalRoleRevision() throws Exception {
        var manifest = manifest(instance(), grant());
        when(client.fetch(User.class, "owner")).thenReturn(Mono.just(user("owner", AT)));
        when(client.fetch(User.class, "operator")).thenReturn(Mono.just(user("operator", AT)));
        assertThat(restorer.preview(manifest, stage).detachAccounts()).isFalse();
        restorer.restore(job("restore-one", false), manifest, stage, ignored -> { }, () -> { });
        var restored = (CallsignGrant) stored.get("CallsignGrant/grant");
        assertThat(restored.getSpec().active()).isTrue();
        assertThat(restored.getSpec().roleRevision()).isEqualTo("original-role-revision");
        assertThat(restored.getSpec().accountCreatedAt()).isEqualTo(AT);
    }

    @Test
    void tighteningAfterCompletedRestoreDoesNotReplayOtherRecordsAndIsIdempotent() throws Exception {
        var manifest = manifest(instance(), grant(), design());
        var job = job("first", false);
        restorer.restore(job, manifest, stage, ignored -> { }, () -> { });
        var changedBusiness = (CardDesign) stored.get("CardDesign/design");
        changedBusiness.setSpec(new CardDesign.Spec("instance", "changed", new CardDesign.Usages(true, false, false), null, true, false, 1L, 100L, "creator", AT, "editor", AT));
        when(client.update(any(Extension.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        job.setDetachAccounts(true);
        restorer.detachRestoredAccounts(job, manifest, stage, () -> { });
        restorer.detachRestoredAccounts(job, manifest, stage, () -> { });
        var owner = (CallsignInstance) stored.get("CallsignInstance/instance");
        var grant = (CallsignGrant) stored.get("CallsignGrant/grant");
        assertThat(owner.getSpec().ownerAccountCreatedAt()).isNull();
        assertThat(owner.getSpec().grantGeneration()).isEqualTo(4);
        assertThat(grant.getSpec().active()).isFalse();
        assertThat(changedBusiness.getSpec().name()).isEqualTo("changed");
        verify(client, org.mockito.Mockito.times(2)).update(any(Extension.class));
        owner.getMetadata().getAnnotations().put(BackupRestorer.RESTORE_JOB, "different-job");
        assertThatThrownBy(() -> restorer.detachRestoredAccounts(job, manifest, stage, () -> { }))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("不属于本恢复任务");
    }

    @Test
    void resumeAcceptsOnlySameJobAndOriginalContent() throws Exception {
        var design = design();
        var manifest = manifest(design);
        var first = job("first", false);
        restorer.restore(first, manifest, stage, ignored -> { }, () -> { });
        restorer.restore(first, manifest, stage, ignored -> { }, () -> { });
        verify(client).create(any(CardDesign.class));
        assertThatThrownBy(() -> restorer.restore(job("second", false), manifest, stage, ignored -> { }, () -> { }))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("不属于本任务");
        var existing = (CardDesign) stored.get("CardDesign/design");
        existing.setSpec(new CardDesign.Spec("instance", "changed", new CardDesign.Usages(true, false, false), null, true, false, 1L, 100L, "creator", AT, "editor", AT));
        assertThatThrownBy(() -> restorer.restore(first, manifest, stage, ignored -> { }, () -> { }))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("内容已变化");
    }

    @Test
    void restoredTaskAndQsoKeepIndependentRevisionsDespiteNewHaloVersions() throws Exception {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso"));
        qso.getMetadata().setVersion(7L);
        qso.setBusinessRevision("qso-revision");
        qso.setActivityName("活动原貌");
        var task = new CardBuildTask();
        task.setMetadata(RequestIdentity.metadata("task"));
        task.getMetadata().setVersion(9L);
        var hint = new CardBuildTask.QsoHint("qso", "qso-revision", "BI1ABC", "JA1XYZ", "2026-01-01",
            "00:00:00", "CW", "20m", "14.050");
        task.setSpec(new CardBuildTask.Spec("instance", "design", CardBuildTask.Scope.SELECTED,
            null, "digest", List.of(new CardBuildTask.PlanCard(1, List.of(hint), null)), null,
            "historical-actor", AT, AT));
        task.setState(CardBuildTask.State.PAUSED);
        // Restore the reference first: it must not depend on recreation order or returned Halo versions.
        var manifest = manifest(task, qso);
        restorer.restore(job("first", false), manifest, stage, ignored -> { }, () -> { });
        var savedQso = (Qso) stored.get("Qso/qso");
        var savedTask = (CardBuildTask) stored.get("CardBuildTask/task");
        assertThat(savedQso.getActivityName()).isEqualTo("活动原貌");
        var savedHint = savedTask.getSpec().plan().getFirst().qsos().getFirst();
        assertThat(savedHint.businessRevision()).isEqualTo("qso-revision");
        assertThat(savedQso.getBusinessRevision()).isEqualTo(savedHint.businessRevision());
        assertThat(savedQso.getMetadata().getVersion()).isEqualTo(2L);
        assertThat(savedHint.call()).isEqualTo("JA1XYZ");
        assertThat(savedTask.getSpec().createdBy()).isEqualTo("historical-actor");
    }

    @Test
    void restoreKeepsUncommittedStaleDecisionForOrdinaryRevisionValidation() throws Exception {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso"));
        qso.getMetadata().setVersion(2L);
        qso.setBusinessRevision("later-edit");
        var entry = new ImportEntry();
        entry.setMetadata(RequestIdentity.metadata("entry"));
        entry.getMetadata().setVersion(4L);
        var decision = new ImportReviewModels.Decision("merge-command", ImportReviewModels.Action.MERGE,
            "qso", "original-edit", Map.of(), Map.of(), false, "actor", AT, AT, ImportEntry.State.MERGED);
        entry.setDecision(decision);
        entry.setState(ImportEntry.State.REVIEW);
        restorer.restore(job("first", false), manifest(entry, qso), stage, ignored -> { }, () -> { });

        var savedEntry = (ImportEntry) stored.get("ImportEntry/entry");
        var savedQso = (Qso) stored.get("Qso/qso");
        assertThat(savedEntry.getDecision()).isEqualTo(decision);
        assertThat(savedQso.getBusinessRevision()).isEqualTo("later-edit");
        assertThat(savedQso.getMetadata().getVersion()).isEqualTo(2L);
        assertThat(savedEntry.getPendingAudit()).isNull();
    }

    private BackupManifest manifest(Extension... values) throws Exception {
        var records = new ArrayList<BackupManifest.RecordFile>();
        for (var value : values) {
            String kind = BackupCatalog.kind(value.getClass().asSubclass(Extension.class));
            String name = value.getMetadata().getName();
            String path = "data/" + kind + "/" + name + ".json";
            Path target = stage.resolve(path);
            Files.createDirectories(target.getParent());
            BackupJson.write(target, value);
            records.add(new BackupManifest.RecordFile(kind, name, path, Files.size(target), BackupArchive.sha256(target)));
        }
        return new BackupManifest(BackupManifest.FORMAT, AT, "2.23.2", records, List.of());
    }

    private static CallsignInstance instance() {
        var value = new CallsignInstance();
        value.setMetadata(RequestIdentity.metadata("instance"));
        value.setSpec(new CallsignInstance.Spec("BI1ABC", "owner", "activity", true, false,
            "historical-actor", AT, "historical-actor", AT, AT, 3));
        return value;
    }

    private static CallsignGrant grant() {
        var value = new CallsignGrant();
        value.setMetadata(RequestIdentity.metadata("grant"));
        value.setSpec(new CallsignGrant.Spec("instance", "operator", AT, "original-role-revision", true,
            CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE, CallsignGrant.Level.READ,
            "historical-actor", AT, "historical-actor", AT, 3));
        return value;
    }

    private static CardDesign design() {
        var value = new CardDesign();
        value.setMetadata(RequestIdentity.metadata("design"));
        value.getMetadata().setVersion(7L);
        value.setSpec(new CardDesign.Spec("instance", "原设计", new CardDesign.Usages(true, false, false), null, true, false, 1L, 100L, "creator", AT, "editor", AT));
        return value;
    }

    private static User user(String name, Instant created) {
        var user = new User();
        user.setMetadata(RequestIdentity.metadata(name));
        user.getMetadata().setCreationTimestamp(created);
        return user;
    }

    private static BackupJob job(String id, boolean detach) {
        var job = new BackupJob();
        job.setMetadata(RequestIdentity.metadata(id));
        job.setSpec(new BackupJob.Spec(BackupJob.Kind.RESTORE, "admin", AT, AT));
        job.setPolicyName("policy");
        job.setDetachAccounts(detach);
        return job;
    }
}
