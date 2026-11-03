package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.importlog.ImportEntry;
import com.bi1kbu.qsl.qso.Qso;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
    public record Preview(int recordCount, int fileCount, List<String> missingAttachments,
        List<AccountCheck> accounts, boolean detachAccounts) { }

    public Preview preflight(BackupManifest manifest, Path stage, String policyName) throws IOException {
        inventory.requireEmpty();
        requirePolicy(policyName);
        for (var entry : manifest.attachments()) { files.preflightAttachment(entry, stage); }
        return preview(manifest, stage);
    }

    public Preview preview(BackupManifest manifest, Path stage) throws IOException {
        var accounts = new LinkedHashMap<String, AccountCheck>();
        for (var record : manifest.records()) {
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
        return new Preview(manifest.records().size(), manifest.attachments().size(), manifest.attachments().stream()
            .filter(file -> file.missingReason() != null).map(file -> file.name() + ": " + file.missingReason()).toList(),
            List.copyOf(accounts.values()), accounts.values().stream().anyMatch(value -> !value.matches()));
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
        var versions = new HashMap<String, BackupVersions.VersionPair>();
        var committed = new HashSet<String>();
        int done = 0;
        for (var attachment : manifest.attachments()) {
            checkRunning.run();
            files.restoreAttachment(attachment, stage, id, job.getSpec().actor(), job.getPolicyName());
            progress.accept(++done);
        }
        // Frozen task versions depend on these objects' final recreated versions.
        var records = new ArrayList<>(manifest.records());
        records.sort(Comparator.comparingInt(record -> switch (record.kind()) {
            case "Qso", "CardDesign", "CardBatch" -> 0;
            case "CardBuildTask", "ImportEntry" -> 2;
            default -> 1;
        }));
        for (var record : records) {
            checkRunning.run();
            var original = inventory.read(stage, record);
            Long sourceVersion = original.getMetadata().getVersion();
            if (original instanceof Qso qso) {
                qso.getMutationReceipts().forEach(receipt -> committed.add(receipt.commandId()));
            }
            var converted = BackupVersions.rebase(original, versions, committed);
            if (!converted.needsReview().isEmpty()) {
                var entry = (ImportEntry) original;
                var review = converted.needsReview().getFirst();
                var before = entry.getState().name();
                entry.setState(ImportEntry.State.REVIEW);
                entry.setDecision(null);
                entry.setError(review.reason());
                entry.setPendingAudit(new AuditEvent(id + ":review:" + record.name(), job.getSpec().createdAt(),
                    job.getSpec().actor(), entry.getSpec().callsignId(), "ImportEntry", record.name(),
                    "RESTORE_IMPORT_REVIEW", List.of(new AuditEvent.Change("state", before, "REVIEW"),
                        new AuditEvent.Change("decision", JsonUtils.objectToJson(review.decision()), null))));
            }
            if (Boolean.TRUE.equals(job.getDetachAccounts())) { detach(original, job); }
            mark(original, job, record);
            var type = BackupCatalog.byKind(record.kind());
            var existing = client.fetch(type, record.name()).block();
            Extension saved;
            if (existing != null) {
                if (!id.equals(annotation(existing, RESTORE_JOB))) {
                    throw conflict("续办发现不属于本任务或内容变化的业务记录: " + record.kind() + "/" + record.name());
                }
                if (!sameContent(existing, original) && Boolean.TRUE.equals(job.getDetachAccounts())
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
            if (sourceVersion != null) {
                versions.put(record.kind() + "/" + record.name(),
                    new BackupVersions.VersionPair(sourceVersion, saved.getMetadata().getVersion()));
            }
            progress.accept(++done);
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
