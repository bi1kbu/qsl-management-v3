package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.eqsl.render.EqslFont;
import com.bi1kbu.qsl.reference.ProfileClaim;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** Restores into an empty QSL dataset; saved ownership markers make interruption recovery explicit. */
public final class BackupRestorer {
    static final String RESTORE_JOB = "qsl-management/restored-by-job";
    private final ReactiveExtensionClient client;
    private final BackupInventory inventory;
    private final BackupFiles files;

    public BackupRestorer(ReactiveExtensionClient client, BackupInventory inventory, BackupFiles files) {
        this.client = client;
        this.inventory = inventory;
        this.files = files;
    }

    public record AccountCheck(String username, java.time.Instant sourceCreatedAt,
        java.time.Instant currentCreatedAt, boolean matches) { }
    public record ClaimAccountCheck(String claimId, String subject, AccountCheck account) { }
    public record Preview(int recordCount, int fileCount, List<String> missingAttachments,
        List<AccountCheck> accounts, boolean detachAccounts, List<ClaimAccountCheck> profileClaims) { }

    public Preview preflight(BackupManifest manifest, Path stage, String policyName) throws IOException {
        inventory.requireEmpty();
        requirePolicy(policyName);
        for (var entry : manifest.attachments()) { files.preflightAttachment(entry, stage); }
        return preview(manifest, stage);
    }

    public Preview preview(BackupManifest manifest, Path stage) throws IOException {
        var accounts = new LinkedHashMap<String, AccountCheck>();
        var profileClaims = new java.util.ArrayList<ClaimAccountCheck>();
        for (var record : manifest.records()) {
            if (record.kind().equals("ProfileClaim")) {
                var claim = (ProfileClaim) inventory.read(stage, record);
                if (claim.getState() == ProfileClaim.State.APPROVED) {
                    profileClaims.add(new ClaimAccountCheck(record.name(), claim.getSpec().subject(), claimAccount(claim)));
                }
            }
            if (!record.kind().equals("CallsignInstance") && !record.kind().equals("CallsignGrant")) { continue; }
            for (var binding : BackupCatalog.currentAccountBindings(inventory.read(stage, record))) {
                var user = binding.username() == null ? null : client.fetch(User.class, binding.username()).block();
                var current = user == null || user.getMetadata().getDeletionTimestamp() != null ? null
                    : user.getMetadata().getCreationTimestamp();
                boolean matches = current != null && current.equals(binding.accountCreatedAt());
                accounts.put(binding.username() + "/" + binding.accountCreatedAt(), new AccountCheck(
                    binding.username(), binding.accountCreatedAt(), current, matches));
            }
        }
        int fonts = (int) manifest.records().stream().filter(record -> record.kind().equals("EqslFont")).count();
        return new Preview(manifest.records().size(), manifest.attachments().size() + fonts, manifest.attachments().stream()
            .filter(file -> file.missingReason() != null).map(file -> file.name() + ": " + file.missingReason()).toList(),
            List.copyOf(accounts.values()), accounts.values().stream().anyMatch(value -> !value.matches()), List.copyOf(profileClaims));
    }

    public void requirePolicy(String name) {
        var policy = name == null ? null : client.fetch(Policy.class, name).block();
        if (policy == null || policy.getSpec() == null || !"local".equals(policy.getSpec().getTemplateName())) {
            throw conflict("请选择目标Halo已有的原生本地附件策略");
        }
    }

    public void restore(BackupJob job, BackupManifest manifest, Path stage, IntConsumer progress,
        Runnable checkRunning) throws IOException {
        requirePolicy(job.getPolicyName());
        String id = job.getMetadata().getName();
        int done = 0;
        checkRunning.run();
        new TelemetryBackup(client).restore(stage, manifest.telemetryCredential(), id);
        for (var attachment : manifest.attachments()) {
            checkRunning.run();
            files.restoreAttachment(attachment, stage, id, job.getSpec().actor(), job.getPolicyName());
            progress.accept(++done);
        }
        // Business revisions and frozen task references are restored verbatim, independently of Halo versions.
        for (var record : manifest.records()) {
            checkRunning.run();
            var original = inventory.read(stage, record);
            if (original instanceof com.bi1kbu.qsl.telemetry.TelemetrySettings settings) {
                settings.setRestoredIdentity(true);
            }
            if (original instanceof EqslFont font) { files.restoreFont(font, stage); }
            if (original instanceof com.bi1kbu.qsl.eqsl.qrz.QrzSettings settings) {
                settings.clearCredentialReferences();
            }
            if (original instanceof com.bi1kbu.qsl.eqsl.send.EqslSendTask task) {
                com.bi1kbu.qsl.eqsl.send.EqslSendService.normalizeRestored(task);
            }
            PaperMailRestore.normalize(original, job);
            if (original instanceof com.bi1kbu.qsl.teammail.TeamMailMessage message
                && message.getState() == com.bi1kbu.qsl.teammail.TeamMailMessage.State.STARTED) {
                // Historical uncertainty must never become another SMTP submission.
                message.setState(com.bi1kbu.qsl.teammail.TeamMailMessage.State.UNKNOWN);
            }
            InvitationRestore.normalize(original, job);
            if (Boolean.TRUE.equals(job.getDetachAccounts())) { detach(original, job); }
            var type = BackupCatalog.byKind(record.kind());
            var existing = client.fetch(type, record.name()).block();
            if (original instanceof ProfileClaim claim && claim.getState() == ProfileClaim.State.APPROVED) {
                ProfileClaimRestore.normalize(claim, job, !ProfileClaimRestore.detached(existing, job) && claimAccount(claim).matches());
            }
            mark(original, job, record);
            Extension saved;
            if (existing != null) {
                if (!id.equals(annotation(existing, RESTORE_JOB))) {
                    throw conflict("续办发现不属于本任务或内容变化的业务记录: " + record.kind() + "/" + record.name());
                }
                if (!sameContent(existing, original) && original instanceof ProfileClaim) {
                    var source = inventory.read(stage, record); mark(source, job, record);
                    if (!sameContent(existing, source)) { throw conflict("恢复期间认领内容已变化"); }
                    original.getMetadata().setVersion(existing.getMetadata().getVersion());
                    saved = client.update(original).block();
                    if (saved == null || !sameContent(saved, original)) { throw conflict("认领解除写入后内容不一致"); }
                } else if (!sameContent(existing, original) && Boolean.TRUE.equals(job.getDetachAccounts())
                    && (existing instanceof CallsignInstance || existing instanceof CallsignGrant)) {
                    // Account identity can change while Halo remains available. A later mismatch may
                    // only tighten the whole-package decision, never restore a removed grant.
                    detach(existing, job);
                    if (!sameContent(existing, original)) { throw conflict("恢复期间实例或授权内容已变化"); }
                    saved = client.update(existing).block();
                } else {
                    if (!sameContent(existing, original)) { throw conflict("续办记录内容已变化: " + record.kind() + "/" + record.name()); }
                    saved = existing;
                }
            } else {
                var expected = canonical(original);
                saved = client.create(original).block();
                if (saved == null || !expected.equals(canonical(saved))) {
                    throw conflict("业务记录恢复后内容不一致: " + record.kind() + "/" + record.name());
                }
            }
            progress.accept(++done);
        }
    }

    private AccountCheck claimAccount(ProfileClaim claim) {
        var account = claim.getSpec().account();
        var user = client.fetch(User.class, account.username()).block();
        var current = user == null || user.getMetadata().getDeletionTimestamp() != null ? null : user.getMetadata().getCreationTimestamp();
        return new AccountCheck(account.username(), account.createdAt(), current, current != null && current.equals(account.createdAt()));
    }

    /** Recheck just the claim identities before finishing a resumed restore; never revive a release. */
    public void recheckRestoredProfileClaims(BackupJob job, BackupManifest manifest, Path stage, Runnable checkRunning) throws IOException {
        for (var record : manifest.records()) {
            if (!record.kind().equals("ProfileClaim")) { continue; }
            checkRunning.run();
            var source = (ProfileClaim) inventory.read(stage, record);
            if (source.getState() != ProfileClaim.State.APPROVED) { continue; }
            var existing = client.fetch(ProfileClaim.class, record.name()).block();
            if (existing == null || !job.getMetadata().getName().equals(annotation(existing, RESTORE_JOB))) {
                throw conflict("认领复核发现记录缺失或不属于本恢复任务");
            }
            if (ProfileClaimRestore.detached(existing, job)) {
                ProfileClaimRestore.normalize(source, job, false); mark(source, job, record);
                if (!sameContent(existing, source)) { throw conflict("恢复期间已解除认领的内容已变化"); }
                continue;
            }
            mark(source, job, record);
            if (!sameContent(existing, source)) { throw conflict("恢复期间认领内容已变化"); }
            if (!claimAccount(source).matches()) {
                ProfileClaimRestore.normalize(existing, job, false);
                var saved = client.update(existing).block();
                if (saved == null || !sameContent(saved, existing)) { throw conflict("认领解除写入后内容不一致"); }
            }
        }
    }

    /** Tightens an already completed restore without replaying its business or audit records. */
    public void detachRestoredAccounts(BackupJob job, BackupManifest manifest, Path stage,
                                       Runnable checkRunning) throws IOException {
        for (var record : manifest.records()) {
            if (!record.kind().equals("CallsignInstance") && !record.kind().equals("CallsignGrant")) {
                continue;
            }
            checkRunning.run();
            var original = inventory.read(stage, record);
            var detached = inventory.read(stage, record);
            mark(original, job, record);
            detach(detached, job);
            mark(detached, job, record);
            var existing = client.fetch(BackupCatalog.byKind(record.kind()), record.name()).block();
            if (existing == null || !job.getMetadata().getName().equals(annotation(existing, RESTORE_JOB))) {
                throw conflict("账号解绑发现记录缺失或不属于本恢复任务: " + record.kind() + "/" + record.name());
            }
            if (sameContent(existing, detached)) {
                continue;
            }
            if (!sameContent(existing, original)) {
                throw conflict("账号解绑发现记录内容已变化: " + record.kind() + "/" + record.name());
            }
            detach(existing, job);
            var saved = client.update(existing).block();
            if (saved == null || !sameContent(saved, detached)) {
                throw conflict("账号解绑写入后内容不一致: " + record.kind() + "/" + record.name());
            }
        }
    }

    private static void mark(Extension value, BackupJob job, BackupManifest.RecordFile record) {
        var metadata = value.getMetadata();
        var annotations = metadata.getAnnotations() == null ? new HashMap<String, String>()
            : new HashMap<>(metadata.getAnnotations());
        annotations.put(RESTORE_JOB, job.getMetadata().getName());
        annotations.put("qsl-management/restored-source-sha256", record.sha256());
        if (metadata.getCreationTimestamp() != null) {
            annotations.put("qsl-management/original-created-at", metadata.getCreationTimestamp().toString());
        }
        metadata.setAnnotations(annotations);
        metadata.setGenerateName(null);
        metadata.setFinalizers(null);
        metadata.setVersion(null);
        metadata.setCreationTimestamp(null);
    }

    private static void detach(Extension value, BackupJob job) {
        var actor = job.getSpec().actor();
        var at = job.getSpec().createdAt();
        if (value instanceof CallsignInstance instance) {
            var s = instance.getSpec();
            instance.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(),
                s.ready(), s.blocked(), s.createdBy(), s.createdAt(), actor, at, null, Math.incrementExact(s.grantGeneration())));
        } else if (value instanceof CallsignGrant grant) {
            var s = grant.getSpec();
            grant.setSpec(s.adjusted(false, s.p01(), s.p02(), s.p03(), actor, at));
        }
    }

    private static String annotation(Extension value, String key) {
        var annotations = value.getMetadata().getAnnotations();
        return annotations == null ? null : annotations.get(key);
    }

    static boolean sameContent(Extension left, Extension right) {
        return canonical(left).equals(canonical(right));
    }

    private static ObjectNode canonical(Extension value) {
        ObjectNode node = JsonUtils.mapper().valueToTree(value);
        ((ObjectNode) node.get("metadata")).remove(List.of("version", "creationTimestamp"));
        return node;
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
