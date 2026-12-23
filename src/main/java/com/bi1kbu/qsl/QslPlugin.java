package com.bi1kbu.qsl;

import com.bi1kbu.qsl.application.ApplicationOperations;
import com.bi1kbu.qsl.application.ApplicationEmailVerification;
import com.bi1kbu.qsl.application.ApplicationPublicRateLimits;
import com.bi1kbu.qsl.application.ApplicationDeadlineService;
import com.bi1kbu.qsl.application.ApplicationFulfilmentService;
import com.bi1kbu.qsl.application.ApplicationSettings;
import com.bi1kbu.qsl.application.ApplicationSiteSettings;
import com.bi1kbu.qsl.application.BureauProposal;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.audit.AuditRetention;
import com.bi1kbu.qsl.audit.AuditRetentionService;
import com.bi1kbu.qsl.backup.BackupJob;
import com.bi1kbu.qsl.backup.BackupService;
import com.bi1kbu.qsl.migration.V2MigrationItem;
import com.bi1kbu.qsl.migration.V2MigrationJob;
import com.bi1kbu.qsl.migration.V2MigrationService;
import com.bi1kbu.qsl.migration.V2MigrationSourceRecord;
import com.bi1kbu.qsl.migration.V2SourceCatalog;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.SharedContestPreset;
import com.bi1kbu.qsl.callsign.SharedContestPresetService;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettings;
import com.bi1kbu.qsl.eqsl.render.EqslFont;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.send.EqslSendService;
import com.bi1kbu.qsl.eqsl.send.EqslSendItem;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eyeball.EyeballActivity;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedImage;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardDesignOrder;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.cardbuild.CardBuildItem;
import com.bi1kbu.qsl.cardbuild.CardBuildService;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.importlog.ImportBatch;
import com.bi1kbu.qsl.importlog.ImportEntry;
import com.bi1kbu.qsl.importlog.ImportService;
import com.bi1kbu.qsl.bulkfill.FillTask;
import com.bi1kbu.qsl.bulkfill.FillItem;
import com.bi1kbu.qsl.bulkfill.FillService;
import com.bi1kbu.qsl.qso.QsoImportMutations;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.papermail.PaperMailNotice;
import com.bi1kbu.qsl.papermail.PaperMailSettings;
import com.bi1kbu.qsl.papermail.PaperMailSiteSettings;
import com.bi1kbu.qsl.papermail.PaperMailOperations;
import com.bi1kbu.qsl.printing.PrintConfiguration;
import com.bi1kbu.qsl.printing.PrintTemplateBinding;
import com.bi1kbu.qsl.teammail.TeamMailMessage;
import com.bi1kbu.qsl.teammail.TeamMailTemplate;
import com.bi1kbu.qsl.teammail.TeamMailOperations;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.BureauService;
import com.bi1kbu.qsl.reference.EquipmentBrand;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.bi1kbu.qsl.reference.EquipmentService;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.reference.ReferenceText;
import com.bi1kbu.qsl.reference.SharedProfile;
import com.bi1kbu.qsl.reference.ProfileClaim;
import com.bi1kbu.qsl.reference.SelfProfileSettings;
import com.bi1kbu.qsl.invitation.RegistrationInvitation;
import com.bi1kbu.qsl.invitation.InvitationRegistration;
import com.bi1kbu.qsl.invitation.InvitationRevocationCommand;
import com.bi1kbu.qsl.invitation.InvitationAccountLifecycle;
import com.bi1kbu.qsl.security.QslDefaultRoles;
import com.bi1kbu.qsl.telemetry.TelemetrySettings;
import com.bi1kbu.qsl.telemetry.TelemetryReportLog;
import com.bi1kbu.qsl.telemetry.TelemetryOperations;
import com.bi1kbu.qsl.telemetry.TelemetryScheduler;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Objects;
import org.springframework.stereotype.Component;
import run.halo.app.core.extension.Plugin;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

@Component
public class QslPlugin extends BasePlugin {
    // Fixed fractional width keeps the String index in chronological order.
    static final DateTimeFormatter APPLICATION_TIME_INDEX = new DateTimeFormatterBuilder().appendInstant(9).toFormatter();

    static String applicationSubmissionIndex(java.time.Instant submittedAt) {
        return submittedAt == null ? null : APPLICATION_TIME_INDEX.format(submittedAt);
    }

    static String cardDesignCreationIndex(java.time.Instant createdAt) {
        return createdAt == null ? null : createdAt.toString();
    }

    static String teamMailTimeIndex(java.time.Instant at) {
        return APPLICATION_TIME_INDEX.format(at);
    }
    private final SchemeManager schemes;
    private final ExtensionClient client;
    private final TelemetryOperations telemetryOperations;
    private final TelemetryScheduler telemetryScheduler;
    private final ApplicationOperations applicationOperations;
    private final ApplicationEmailVerification applicationEmailVerification;
    private final ApplicationPublicRateLimits applicationRateLimits;
    private final ApplicationDeadlineService applicationDeadlines;
    private final ApplicationFulfilmentService applicationFulfilment;
    private final AuditRetentionService auditRetention;
    private final CardOperations cardOperations;
    private final EqslOperations eqslOperations;
    private final PaperMailOperations paperMailOperations;
    private final TeamMailOperations teamMailOperations;
    private final EqslSendService eqslSends;
    private final ReceivedOperations receivedOperations;
    private final CallsignOperations callsignOperations;
    private final QsoOperations qsoOperations;
    private final ReferenceOperations referenceOperations;
    private final ImportService imports;
    private final FillService fills;
    private final CardBuildService cardBuilds;
    private final BackupService backups;
    private final V2MigrationService migrations;
    private final InvitationAccountLifecycle invitationAccounts;
    private final QslDefaultRoles defaultRoles;

    public QslPlugin(PluginContext context, SchemeManager schemes, ExtensionClient client,
                     CardOperations cardOperations,
                     CallsignOperations callsignOperations, QsoOperations qsoOperations,
                     ReferenceOperations referenceOperations, ImportService imports, FillService fills,
                     CardBuildService cardBuilds, ReceivedOperations receivedOperations, AuditRetentionService auditRetention,
                     BackupService backups, V2MigrationService migrations, ApplicationOperations applicationOperations, ApplicationDeadlineService applicationDeadlines,
                     ApplicationFulfilmentService applicationFulfilment, ApplicationEmailVerification applicationEmailVerification,
                     ApplicationPublicRateLimits applicationRateLimits, EqslOperations eqslOperations,
                     EqslSendService eqslSends, InvitationAccountLifecycle invitationAccounts, QslDefaultRoles defaultRoles,
                     PaperMailOperations paperMailOperations, TeamMailOperations teamMailOperations,
                     TelemetryOperations telemetryOperations, TelemetryScheduler telemetryScheduler) {
        super(context);
        this.client = client;
        this.schemes = schemes;
        this.telemetryOperations = telemetryOperations;
        this.telemetryScheduler = telemetryScheduler;
        this.applicationOperations = applicationOperations;
        this.applicationEmailVerification = applicationEmailVerification;
        this.applicationRateLimits = applicationRateLimits;
        this.applicationDeadlines = applicationDeadlines;
        this.applicationFulfilment = applicationFulfilment;
        this.auditRetention = auditRetention;
        this.cardOperations = cardOperations;
        this.eqslOperations = eqslOperations;
        this.paperMailOperations = paperMailOperations;
        this.teamMailOperations = teamMailOperations;
        this.eqslSends = eqslSends;
        this.receivedOperations = receivedOperations;
        this.callsignOperations = callsignOperations;
        this.qsoOperations = qsoOperations;
        this.referenceOperations = referenceOperations;
        this.imports = imports;
        this.fills = fills;
        this.cardBuilds = cardBuilds;
        this.backups = backups;
        this.migrations = migrations;
        this.invitationAccounts = invitationAccounts;
        this.defaultRoles = defaultRoles;
    }

    @Override
    public void start() {
        client.fetch(Plugin.class, "qsl-management").ifPresent(peer -> {
            var phase = peer.getStatus() == null ? null : peer.getStatus().getPhase();
            if (!Boolean.FALSE.equals(peer.getSpec().getEnabled())
                || (phase != Plugin.Phase.DISABLED && phase != Plugin.Phase.STOPPED)) {
                throw new IllegalStateException("请先停用旧插件（qsl-management），等待停止后再启用 v3。");
            }
        });
        // Both plugins use the host class lock to claim the same source GVKs atomically.
        synchronized (SchemeManager.class) {
            V2SourceCatalog.register(schemes);
        }
        defaultRoles.ensureCreated();
        schemes.register(BackupJob.class);
        schemes.register(TelemetrySettings.class);
        schemes.register(TelemetryReportLog.class, indexes -> {
            indexes.add(IndexSpecs.<TelemetryReportLog, String>single("spec.createdAt", String.class)
                .indexFunc(value -> APPLICATION_TIME_INDEX.format(value.getSpec().createdAt())));
            indexes.add(IndexSpecs.<TelemetryReportLog, Integer>single("attemptCount", Integer.class)
                .indexFunc(TelemetryReportLog::getAttemptCount));
            indexes.add(IndexSpecs.<TelemetryReportLog, String>single("outcome", String.class)
                .indexFunc(value -> value.getOutcome().name()));
        });
        schemes.register(V2MigrationJob.class);
        schemes.register(V2MigrationSourceRecord.class);
        schemes.register(V2MigrationItem.class);
        schemes.register(ApplicationSettings.class);
        schemes.register(ApplicationSiteSettings.class);
        schemes.register(CardApplication.class, indexes -> {
            indexes.add(IndexSpecs.<CardApplication, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
            indexes.add(IndexSpecs.<CardApplication, String>single("spec.submittedAt", String.class)
                .indexFunc(value -> applicationSubmissionIndex(value.getSpec().submittedAt())));
            indexes.add(IndexSpecs.<CardApplication, String>single("spec.kind", String.class)
                .indexFunc(value -> value.getSpec().kind().name()));
            indexes.add(IndexSpecs.<CardApplication, String>single("spec.call", String.class)
                .indexFunc(value -> value.getSpec().call()));
            indexes.add(IndexSpecs.<CardApplication, String>single("callSubject", String.class)
                .indexFunc(CardApplication::callSubject));
            indexes.add(IndexSpecs.<CardApplication, String>single("state", String.class)
                .indexFunc(value -> value.getState().name()));
            indexes.add(IndexSpecs.<CardApplication, String>multi("reservedDesignIds", String.class)
                .indexFunc(CardApplication::reservedDesignIds));
            indexes.add(IndexSpecs.<CardApplication, String>multi("currentRequestKeys", String.class)
                .unique(true).indexFunc(CardApplication::currentRequestKeys));
        });
        schemes.register(BureauProposal.class, indexes -> {
            indexes.add(IndexSpecs.<BureauProposal, String>single("auditPending", String.class)
                .indexFunc(value -> Boolean.toString(value.getPendingAudit() != null)));
            indexes.add(IndexSpecs.<BureauProposal, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
            indexes.add(IndexSpecs.<BureauProposal, String>single("spec.applicationId", String.class)
                .indexFunc(value -> value.getSpec().applicationId()));
            indexes.add(IndexSpecs.<BureauProposal, String>single("spec.submittedAt", String.class)
                .indexFunc(value -> APPLICATION_TIME_INDEX.format(value.getSpec().submittedAt())));
            indexes.add(IndexSpecs.<BureauProposal, String>single("state", String.class)
                .indexFunc(value -> value.getState().name()));
        });
        schemes.register(CardBuildTask.class, indexes -> {
            indexes.add(IndexSpecs.<CardBuildTask, String>single("spec.callsignId", String.class)
                .indexFunc(task -> task.getSpec().callsignId()));
        });
        schemes.register(CardBuildItem.class, indexes -> {
            indexes.add(IndexSpecs.<CardBuildItem, String>single("taskId", String.class)
                .indexFunc(item -> item.getSpec().taskId()));
            indexes.add(IndexSpecs.<CardBuildItem, String>single("state", String.class)
                .indexFunc(item -> item.getState().name()));
        });
        schemes.register(FillTask.class, indexes -> {
            indexes.add(IndexSpecs.<FillTask, String>single("callsignId", String.class)
                .indexFunc(task -> task.getSpec().callsignId()));
        });
        schemes.register(FillItem.class, indexes -> {
            indexes.add(IndexSpecs.<FillItem, String>single("taskId", String.class)
                .indexFunc(item -> item.getSpec().taskId()));
            indexes.add(IndexSpecs.<FillItem, Integer>single("number", Integer.class)
                .indexFunc(item -> item.getSpec().number()));
            indexes.add(IndexSpecs.<FillItem, String>single("state", String.class)
                .indexFunc(item -> item.getState().name()));
        });
        schemes.register(ImportBatch.class, indexes -> {
            indexes.add(IndexSpecs.<ImportBatch, String>single("callsignId", String.class)
                .indexFunc(batch -> batch.getSpec().callsignId()));
            indexes.add(IndexSpecs.<ImportBatch, String>single("attachmentName", String.class)
                .indexFunc(batch -> batch.getSpec().attachmentName()));
        });
        schemes.register(ImportEntry.class, indexes -> {
            indexes.add(IndexSpecs.<ImportEntry, String>single("batchId", String.class)
                .indexFunc(entry -> entry.getSpec().batchId()));
            indexes.add(IndexSpecs.<ImportEntry, Integer>single("number", Integer.class)
                .indexFunc(entry -> entry.getSpec().number()));
            indexes.add(IndexSpecs.<ImportEntry, String>single("state", String.class)
                .indexFunc(entry -> entry.getState().name()));
        });
        schemes.register(AuditRetention.class);
        schemes.register(DailyAudit.class, indexes -> {
            indexes.add(IndexSpecs.<DailyAudit, String>single("occurrenceFrom", String.class)
                .indexFunc(day -> day.getSpec().occurrenceFrom()));
            indexes.add(IndexSpecs.<DailyAudit, String>single("occurrenceTo", String.class)
                .indexFunc(day -> day.getSpec().occurrenceTo()));
            indexes.add(IndexSpecs.<DailyAudit, String>single("spec.date", String.class)
                .indexFunc(day -> day.getSpec().date().toString()));
            indexes.add(IndexSpecs.<DailyAudit, String>multi("eventIds", String.class)
                .indexFunc(day -> day.getSpec().entries().stream().map(event -> event.id()).collect(java.util.stream.Collectors.toSet())));
        });
        schemes.register(Bureau.class, indexes -> {
            indexes.add(IndexSpecs.<Bureau, String>single("search", String.class)
                .indexFunc(BureauService::search));
            indexes.add(IndexSpecs.<Bureau, String>single("enabled", String.class)
                .indexFunc(value -> Boolean.toString(value.getSpec().enabled())));
            indexes.add(IndexSpecs.<Bureau, String>single("deleted", String.class)
                .indexFunc(value -> Boolean.toString(value.getSpec().deleted())));
            indexes.add(IndexSpecs.<Bureau, String>single("auditPending", String.class)
                .indexFunc(value -> Boolean.toString(value.getPendingAudit() != null)));
        });
        schemes.register(EquipmentBrand.class, indexes -> indexes.add(
            IndexSpecs.<EquipmentBrand, String>single("search", String.class)
                .indexFunc(brand -> ReferenceText.key(brand.getSpec().label()))));
        schemes.register(EquipmentModel.class, indexes -> {
            indexes.add(IndexSpecs.<EquipmentModel, String>single("category", String.class)
                .indexFunc(model -> model.getSpec().category().name()));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("review", String.class)
                .indexFunc(model -> model.getSpec().review().name()));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("deleted", String.class)
                .indexFunc(model -> Boolean.toString(model.getSpec().deleted())));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("proposal", String.class)
                .indexFunc(model -> Boolean.toString(model.getSpec().originalName() != null)));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("search", String.class)
                .indexFunc(model -> ReferenceText.key(model.getSpec().name() + " "
                    + Objects.requireNonNullElse(model.getSpec().chineseName(), "") + " "
                    + String.join(" ", model.getSpec().aliases()) + " "
                    + Objects.requireNonNullElse(model.getSpec().originalName(), ""))));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("brand", String.class)
                .indexFunc(model -> EquipmentService.brandKey(model.getSpec().brand())));
            indexes.add(IndexSpecs.<EquipmentModel, String>multi("matchKeys", String.class)
                .unique(true).indexFunc(EquipmentService::matchKeys));
            indexes.add(IndexSpecs.<EquipmentModel, String>single("proposalKey", String.class)
                .unique(true).indexFunc(model -> model.getSpec().originalName() == null ? null
                    : model.getSpec().category().name() + ":" + ReferenceText.key(model.getSpec().originalName())));
        });
        schemes.register(SharedProfile.class, indexes -> {
            indexes.add(IndexSpecs.<SharedProfile, String>single("subject", String.class)
                .unique(true).indexFunc(profile -> profile.getSpec().subject()));
            indexes.add(IndexSpecs.<SharedProfile, String>single("deleted", String.class)
                .indexFunc(profile -> Boolean.toString(profile.getSpec().deleted())));
            indexes.add(IndexSpecs.<SharedProfile, String>single("search", String.class)
                .indexFunc(profile -> ReferenceText.key(profile.getSpec().subject() + " "
                    + Objects.requireNonNullElse(profile.getSpec().note(), "") + " "
                    + Objects.requireNonNullElse(profile.getSpec().email(), ""))));
        });
        schemes.register(ProfileClaim.class, indexes -> {
            indexes.add(IndexSpecs.<ProfileClaim, String>single("spec.account.username", String.class)
                .indexFunc(claim -> claim.getSpec().account().username()));
            indexes.add(IndexSpecs.<ProfileClaim, String>single("spec.account.createdAt", String.class)
                .indexFunc(claim -> claim.getSpec().account().createdAt().toString()));
            indexes.add(IndexSpecs.<ProfileClaim, String>single("spec.subject", String.class)
                .indexFunc(claim -> claim.getSpec().subject()));
            indexes.add(IndexSpecs.<ProfileClaim, String>single("state", String.class)
                .indexFunc(claim -> claim.getState().name()));
            indexes.add(IndexSpecs.<ProfileClaim, String>single("profileId", String.class)
                .indexFunc(ProfileClaim::getProfileId));
            indexes.add(IndexSpecs.<ProfileClaim, String>single("activeSubject", String.class)
                .unique(true).indexFunc(ProfileClaim::activeSubject));
        });
        schemes.register(SelfProfileSettings.class);
        schemes.register(RegistrationInvitation.class, indexes -> {
            indexes.add(IndexSpecs.<RegistrationInvitation, String>single("spec.sponsor.username", String.class)
                .indexFunc(invitation -> invitation.getSpec().sponsor().username()));
            indexes.add(IndexSpecs.<RegistrationInvitation, String>single("spec.sponsor.createdAt", String.class)
                .indexFunc(invitation -> invitation.getSpec().sponsor().createdAt().toString()));
            indexes.add(IndexSpecs.<RegistrationInvitation, String>single("spec.tokenDigest", String.class)
                .unique(true).indexFunc(invitation -> invitation.getSpec().tokenDigest()));
            indexes.add(IndexSpecs.<RegistrationInvitation, String>single("unused", String.class)
                .indexFunc(invitation -> invitation.hasRemainingUses() && invitation.getRevokedAt() == null
                    && invitation.getMetadata().getDeletionTimestamp() == null ? "true" : "false"));
            indexes.add(IndexSpecs.<RegistrationInvitation, Long>single("createdAtEpochMilli", Long.class)
                .indexFunc(invitation -> invitation.getSpec().createdAt().toEpochMilli()));
            indexes.add(IndexSpecs.<RegistrationInvitation, Long>single("expiresAtEpochMilli", Long.class)
                .indexFunc(invitation -> invitation.getSpec().expiresAt().toEpochMilli()));
            indexes.add(IndexSpecs.<RegistrationInvitation, String>single("pendingAudit.action", String.class)
                .indexFunc(invitation -> invitation.getPendingAudit() == null ? null : invitation.getPendingAudit().action()));
        });
        schemes.register(InvitationRevocationCommand.class, indexes -> {
            indexes.add(IndexSpecs.<InvitationRevocationCommand, String>single("spec.account.username", String.class)
                .indexFunc(command -> command.getSpec().account().username()));
            indexes.add(IndexSpecs.<InvitationRevocationCommand, String>single("spec.account.createdAt", String.class)
                .indexFunc(command -> command.getSpec().account().createdAt().toString()));
            indexes.add(IndexSpecs.<InvitationRevocationCommand, String>single("state", String.class)
                .indexFunc(command -> command.getState().name()));
            indexes.add(IndexSpecs.<InvitationRevocationCommand, String>single("active", String.class)
                .indexFunc(command -> Boolean.toString(command.active())));
            indexes.add(IndexSpecs.<InvitationRevocationCommand, Long>single("spec.cutoffEpochMilli", Long.class)
                .indexFunc(command -> command.getSpec().cutoff().toEpochMilli()));
        });
        schemes.register(InvitationRegistration.class, indexes -> indexes.add(
            IndexSpecs.<InvitationRegistration, String>single("reservedCallsign", String.class)
                .unique(true).indexFunc(InvitationRegistration::reservedCallsign)));
        schemes.register(CallsignGrant.class, indexes -> {
            indexes.add(IndexSpecs.<CallsignGrant, String>single("spec.callsignId", String.class)
                .indexFunc(grant -> grant.getSpec().callsignId()));
            indexes.add(IndexSpecs.<CallsignGrant, String>single("spec.username", String.class)
                .indexFunc(grant -> grant.getSpec().username()));
        });
        schemes.register(CallsignInstance.class, indexes -> {
            indexes.add(IndexSpecs.<CallsignInstance, String>single("createdBySuperuser", String.class)
                .indexFunc(instance -> instance.getCreatedBySuperuser() == null
                    ? null : instance.getCreatedBySuperuser().toString()));
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.ownerUsername", String.class)
                .indexFunc(instance -> instance.getSpec().ownerUsername()));
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.ready", String.class)
                .indexFunc(instance -> Boolean.toString(instance.getSpec().ready())));
            indexes.add(IndexSpecs.<CallsignInstance, String>single("spec.blocked", String.class)
                .indexFunc(instance -> Boolean.toString(instance.getSpec().blocked())));
        });
        schemes.register(Activity.class, indexes -> {
            indexes.add(IndexSpecs.<Activity, String>single("spec.callsignId", String.class)
                .indexFunc(activity -> activity.getSpec().callsignId()));
            indexes.add(IndexSpecs.<Activity, String>single("search", String.class)
                .indexFunc(com.bi1kbu.qsl.callsign.ActivityService::search));
            indexes.add(IndexSpecs.<Activity, String>single("deleted", String.class)
                .indexFunc(activity -> Boolean.toString(activity.details().deleted())));
            indexes.add(IndexSpecs.<Activity, String>single("auditPending", String.class)
                .indexFunc(activity -> Boolean.toString(activity.getPendingAudit() != null)));
        });
        schemes.register(SharedContestPreset.class, indexes -> {
            indexes.add(IndexSpecs.<SharedContestPreset, String>single("spec.name", String.class)
                .indexFunc(value -> value.getSpec().name()));
            indexes.add(IndexSpecs.<SharedContestPreset, String>single("available", String.class)
                .indexFunc(SharedContestPresetService::available));
        });
        schemes.register(Qso.class, indexes -> {
            indexes.add(IndexSpecs.<Qso, String>multi("sourceKeys", String.class)
                .unique(true).indexFunc(qso -> java.util.Set.copyOf(QsoImportMutations.sourceKeys(qso))));
            indexes.add(IndexSpecs.<Qso, String>multi("importBatchIds", String.class)
                .indexFunc(qso -> java.util.Set.copyOf(QsoImportMutations.importBatchIds(qso))));
            indexes.add(IndexSpecs.<Qso, String>single("candidateKey", String.class)
                .indexFunc(qso -> QsoService.candidateKey(qso.getSpec().fields())));
            indexes.add(IndexSpecs.<Qso, String>single("spec.callsignId", String.class)
                .indexFunc(qso -> qso.getSpec().callsignId()));
            indexes.add(IndexSpecs.<Qso, String>single("spec.activityId", String.class)
                .indexFunc(qso -> qso.getSpec().activityId()));
            indexes.add(IndexSpecs.<Qso, String>single("deleted", String.class)
                .indexFunc(qso -> Boolean.toString(qso.getDeleted())));
            indexes.add(IndexSpecs.<Qso, String>single("qsoDate", String.class)
                .indexFunc(qso -> Objects.toString(qso.getSpec().fields().qsoDate(), null)));
            indexes.add(IndexSpecs.<Qso, String>single("occurredAt", String.class).indexFunc(QsoQuery::occurredAt));
            indexes.add(IndexSpecs.<Qso, String>single("stationCallSubject", String.class)
                .indexFunc(qso -> CallsignSubject.suggestion(qso.getSpec().fields().stationCallsign())));
            indexes.add(IndexSpecs.<Qso, String>single("band", String.class)
                .indexFunc(qso -> QsoQuery.key(qso.getSpec().fields().band())));
            indexes.add(IndexSpecs.<Qso, String>single("mode", String.class)
                .indexFunc(qso -> QsoQuery.key(qso.getSpec().fields().mode())));
            indexes.add(IndexSpecs.<Qso, String>single("callSubject", String.class)
                .indexFunc(qso -> CallsignSubject.recorded(qso.getSpec().fields())));
            indexes.add(IndexSpecs.<Qso, String>single("auditPending", String.class)
                .indexFunc(qso -> Boolean.toString(qso.getPendingAudit() != null)));
            indexes.add(IndexSpecs.<Qso, String>single("referencePending", String.class)
                .indexFunc(qso -> Boolean.toString(qso.getPendingReference() != null)));
        });
        schemes.register(CardDesignOrder.class);
        schemes.register(PaperMailSiteSettings.class);
        schemes.register(PaperMailSettings.class, indexes -> indexes.add(
            IndexSpecs.<PaperMailSettings, String>single("spec.callsignId", String.class)
                .unique(true).indexFunc(value -> value.getSpec().callsignId())));
        schemes.register(PaperMailNotice.class, indexes -> {
            indexes.add(IndexSpecs.<PaperMailNotice, String>single("spec.event.callsignId", String.class)
                .indexFunc(value -> value.getSpec().event().callsignId()));
            indexes.add(IndexSpecs.<PaperMailNotice, String>single("spec.event.sourceId", String.class)
                .indexFunc(value -> value.getSpec().event().sourceId()));
            indexes.add(IndexSpecs.<PaperMailNotice, String>single("spec.event.occurredAt", String.class)
                .indexFunc(value -> applicationSubmissionIndex(value.getSpec().event().occurredAt())));
        });
        schemes.register(EqslFont.class);
        schemes.register(TeamMailTemplate.class, indexes -> {
            indexes.add(IndexSpecs.<TeamMailTemplate, String>single("spec.enabled", String.class)
                .indexFunc(value -> Boolean.toString(value.getSpec().enabled())));
            indexes.add(IndexSpecs.<TeamMailTemplate, String>single("spec.updatedAt", String.class)
                .indexFunc(value -> teamMailTimeIndex(value.getSpec().updatedAt())));
        });
        schemes.register(TeamMailMessage.class, indexes -> {
            indexes.add(IndexSpecs.<TeamMailMessage, String>single("spec.creator.username", String.class)
                .indexFunc(value -> value.getSpec().creator().username()));
            indexes.add(IndexSpecs.<TeamMailMessage, String>single("spec.creator.createdAt", String.class)
                .indexFunc(value -> value.getSpec().creator().createdAt().toString()));
            indexes.add(IndexSpecs.<TeamMailMessage, String>single("spec.createdAt", String.class)
                .indexFunc(value -> teamMailTimeIndex(value.getSpec().createdAt())));
            indexes.add(IndexSpecs.<TeamMailMessage, String>single("state", String.class)
                .indexFunc(value -> value.getState().name()));
        });
        schemes.register(PrintConfiguration.class, indexes -> {
            indexes.add(IndexSpecs.<PrintConfiguration, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
            indexes.add(IndexSpecs.<PrintConfiguration, String>single("spec.calibrationKey", String.class)
                .unique(true).indexFunc(value -> value.getSpec().calibrationKey()));
        });
        schemes.register(PrintTemplateBinding.class, indexes -> {
            indexes.add(IndexSpecs.<PrintTemplateBinding, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
            indexes.add(IndexSpecs.<PrintTemplateBinding, String>single("activeKey", String.class)
                .unique(true).indexFunc(PrintTemplateBinding::activeKey));
        });
        schemes.register(EqslTemplate.class, indexes -> {
            indexes.add(IndexSpecs.<EqslTemplate, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
            indexes.add(IndexSpecs.<EqslTemplate, String>multi("imageAttachmentNames", String.class)
                .indexFunc(value -> value.imagesForRetention().stream()
                    .map(com.bi1kbu.qsl.card.CardImage::attachmentName)
                    .collect(java.util.stream.Collectors.toSet())));
        });
        schemes.register(EqslMailTemplate.class, indexes -> {
            indexes.add(IndexSpecs.<EqslMailTemplate, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
        });
        schemes.register(QrzSettings.class);
        schemes.register(EqslCard.class, indexes -> {
            indexes.add(IndexSpecs.<EqslCard, String>single("recordCreatedAt", String.class)
                .indexFunc(value -> value.getSpec().createdAt() == null ? "" : APPLICATION_TIME_INDEX.format(value.getSpec().createdAt())));
            indexes.add(IndexSpecs.<EqslCard, String>single("snapshotCallSubjectSearch", String.class)
                .indexFunc(com.bi1kbu.qsl.card.CardRecordsQuery::snapshotCallSubjectSearch));
            indexes.add(IndexSpecs.<EqslCard, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
            indexes.add(IndexSpecs.<EqslCard, String>multi("imageAttachmentNames", String.class)
                .indexFunc(value -> value.imagesForRetention().stream()
                    .map(com.bi1kbu.qsl.card.CardImage::attachmentName)
                    .collect(java.util.stream.Collectors.toSet())));
            indexes.add(IndexSpecs.<EqslCard, String>single("spec.qsoId", String.class)
                .indexFunc(value -> value.getSpec().qsoId()));
            indexes.add(IndexSpecs.<EqslCard, String>single("activeQsoKey", String.class)
                .indexFunc(EqslCard::activeQsoKey).unique(true));
        });
        schemes.register(EqslSendTask.class, indexes -> {
            indexes.add(IndexSpecs.<EqslSendTask, String>single("taskType", String.class)
                .indexFunc(task -> task.kind().name()));
            indexes.add(IndexSpecs.<EqslSendTask, String>single("state", String.class)
                .indexFunc(task -> task.getState().name()));
            indexes.add(IndexSpecs.<EqslSendTask, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
            indexes.add(IndexSpecs.<EqslSendTask, String>multi("imageAttachmentNames", String.class)
                .indexFunc(value -> value.imagesForRetention().stream()
                    .map(com.bi1kbu.qsl.card.CardImage::attachmentName)
                    .collect(java.util.stream.Collectors.toSet())));
        });
        schemes.register(EqslSendItem.class, indexes -> {
            indexes.add(IndexSpecs.<EqslSendItem, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
            indexes.add(IndexSpecs.<EqslSendItem, String>single("spec.taskId", String.class)
                .indexFunc(value -> value.getSpec().taskId()));
        });
        schemes.register(EqslSendAttempt.class, indexes -> {
            indexes.add(IndexSpecs.<EqslSendAttempt, String>single("state", String.class)
                .indexFunc(value -> value.getState().name()));
            indexes.add(IndexSpecs.<EqslSendAttempt, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
            indexes.add(IndexSpecs.<EqslSendAttempt, String>multi("imageAttachmentNames", String.class)
                .indexFunc(value -> value.imagesForRetention().stream()
                    .map(com.bi1kbu.qsl.card.CardImage::attachmentName)
                    .collect(java.util.stream.Collectors.toSet())));
            indexes.add(IndexSpecs.<EqslSendAttempt, String>single("spec.taskId", String.class)
                .indexFunc(value -> value.getSpec().taskId()));
            indexes.add(IndexSpecs.<EqslSendAttempt, String>single("spec.cardId", String.class)
                .indexFunc(value -> value.getSpec().cardId()));
        });
        schemes.register(CardDesign.class, indexes -> {
            indexes.add(IndexSpecs.<CardDesign, String>single("deleted", String.class)
                .indexFunc(value -> Boolean.toString(value.getSpec().isDeleted())));
            indexes.add(IndexSpecs.<CardDesign, String>single("enabled", String.class)
                .indexFunc(value -> Boolean.toString(value.getSpec().isEnabled())));
            indexes.add(IndexSpecs.<CardDesign, String>multi("usages", String.class)
                .indexFunc(value -> value.getSpec().usages().types()));
            indexes.add(IndexSpecs.<CardDesign, String>single("createdAt", String.class)
                .indexFunc(value -> cardDesignCreationIndex(value.getSpec().createdAt())));
            indexes.add(IndexSpecs.<CardDesign, String>multi("imageAttachmentNames", String.class)
                .indexFunc(value -> value.imagesForRetention().stream()
                    .map(com.bi1kbu.qsl.card.CardImage::attachmentName).collect(java.util.stream.Collectors.toSet())));
            indexes.add(IndexSpecs.<CardDesign, String>single("spec.callsignId", String.class)
                .indexFunc(design -> design.getSpec().callsignId()));
            indexes.add(IndexSpecs.<CardDesign, String>single("auditPending", String.class)
                .indexFunc(design -> Boolean.toString(design.getPendingAudit() != null)));
        });
        schemes.register(ReceivedItem.class, indexes -> {
            indexes.add(IndexSpecs.<ReceivedItem, String>multi("pendingReceivedMoveCards", String.class)
                .indexFunc(ReceivedItem::pendingMoveCards));
            indexes.add(IndexSpecs.<ReceivedItem, String>single("spec.callsignId", String.class)
                .indexFunc(item -> item.getSpec().callsignId()));
            indexes.add(IndexSpecs.<ReceivedItem, Long>single("spec.sequence", Long.class)
                .indexFunc(item -> item.getSpec().sequence()));
            indexes.add(IndexSpecs.<ReceivedItem, String>single("displayNumber", String.class)
                .indexFunc(item -> ReceivedItem.number(item.getSpec().sequence())));
            indexes.add(IndexSpecs.<ReceivedItem, String>single("instanceNumber", String.class)
                .unique(true).indexFunc(item -> item.getSpec().callsignId() + ":" + item.getSpec().sequence()));
            indexes.add(IndexSpecs.<ReceivedItem, String>single("softDeleted", String.class)
                .indexFunc(item -> Boolean.toString(item.isSoftDeleted())));
            indexes.add(IndexSpecs.<ReceivedItem, String>single("spec.fields.kind", String.class)
                .indexFunc(item -> item.getSpec().fields().kind().name()));
            indexes.add(IndexSpecs.<ReceivedItem, String>single("callSubject", String.class)
                .indexFunc(ReceivedItem::callSubject));
            indexes.add(IndexSpecs.<ReceivedItem, String>single("spec.fields.receivedDate", String.class)
                .indexFunc(item -> item.getSpec().fields().receivedDate()));
            indexes.add(IndexSpecs.<ReceivedItem, String>multi("imageAttachmentNames", String.class)
                .indexFunc(item -> java.util.stream.Stream.concat(item.getImages().stream(),
                    item.getImageHistory().stream()).map(ReceivedImage::attachmentName).collect(java.util.stream.Collectors.toSet())));
        });
        schemes.register(EyeballActivity.class, indexes -> {
            indexes.add(IndexSpecs.<EyeballActivity, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
        });
        schemes.register(EyeballExchange.class, indexes -> {
            indexes.add(IndexSpecs.<EyeballExchange, String>single("kind", String.class)
                .indexFunc(value -> value.kind().name()));
            indexes.add(IndexSpecs.<EyeballExchange, String>single("spec.callsignId", String.class)
                .indexFunc(value -> value.getSpec().callsignId()));
        });
        schemes.register(Card.class, indexes -> {
            indexes.add(IndexSpecs.<Card, String>single("recordCreatedAt", String.class)
                .indexFunc(value -> value.getSpec().createdAt() == null ? "" : APPLICATION_TIME_INDEX.format(value.getSpec().createdAt())));
            indexes.add(IndexSpecs.<Card, String>single("applicationId", String.class)
                .indexFunc(card -> card.getApplicationSource() == null ? null : card.getApplicationSource().applicationId()));
            indexes.add(IndexSpecs.<Card, String>single("snapshotCallSubjectSearch", String.class)
                .indexFunc(com.bi1kbu.qsl.card.CardQuery::snapshotCallSubjectSearch));
            indexes.add(IndexSpecs.<Card, String>multi("snapshotCallSubjects", String.class)
                .indexFunc(Card::counterpartSubjects));
            indexes.add(IndexSpecs.<Card, String>multi("currentReceivedIds", String.class)
                .indexFunc(Card::currentReceivedIds));
            indexes.add(IndexSpecs.<Card, String>multi("allReceivedIds", String.class)
                .indexFunc(Card::allReceivedIds));
            indexes.add(IndexSpecs.<Card, String>single("counterpartCallSubjectSearch", String.class)
                .indexFunc(com.bi1kbu.qsl.card.ReceivedCardLinks::searchableSubjects));
            indexes.add(IndexSpecs.<Card, String>single("preissuedBlank", String.class)
                .indexFunc(card -> Boolean.toString(card.isPreissuedBlank())));
            indexes.add(IndexSpecs.<Card, String>single("handoverStatus", String.class)
                .indexFunc(card -> card.getHandover() == null ? null : card.getHandover().status().name()));
            indexes.add(IndexSpecs.<Card, String>single("type", String.class)
                .indexFunc(card -> card.type().name()));
            indexes.add(IndexSpecs.<Card, String>single("exchangeId", String.class)
                .indexFunc(card -> card.getEyeball() == null ? null : card.getEyeball().exchangeId()));
            indexes.add(IndexSpecs.<Card, String>multi("imageAttachmentName", String.class)
                .indexFunc(value -> value.imagesForRetention().stream()
                    .map(com.bi1kbu.qsl.card.CardImage::attachmentName).collect(java.util.stream.Collectors.toSet())));
            indexes.add(IndexSpecs.<Card, String>single("auditPending", String.class)
                .indexFunc(card -> Boolean.toString(card.getPendingAudit() != null)));
            indexes.add(IndexSpecs.<Card, String>single("spec.callsignId", String.class)
                .indexFunc(card -> card.getSpec().callsignId()));
            indexes.add(IndexSpecs.<Card, String>single("spec.cardDesignId", String.class)
                .indexFunc(card -> card.getSpec().cardDesignId()));
            indexes.add(IndexSpecs.<Card, String>single("spec.stage", String.class)
                .indexFunc(card -> card.getSpec().stage().name()));
            indexes.add(IndexSpecs.<Card, String>single("spec.released", String.class)
                .indexFunc(card -> Boolean.toString(card.getSpec().released())));
            indexes.add(IndexSpecs.<Card, String>single("voided", String.class)
                .indexFunc(card -> Boolean.toString(card.voided())));
            indexes.add(IndexSpecs.<Card, String>single("spec.deleted", String.class)
                .indexFunc(card -> Boolean.toString(card.getSpec().deleted())));
            indexes.add(IndexSpecs.<Card, String>multi("spec.currentQsoIds", String.class)
                .unique(true).indexFunc(card -> card.currentQsoIds()));
        });
        schemes.register(Parcel.class, indexes -> {
            indexes.add(IndexSpecs.<Parcel, String>multi("confirmationGroupIds", String.class)
                .indexFunc(parcel -> parcel.getSpec().groups().stream().map(Parcel.ConfirmationGroup::groupId)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet())));
            indexes.add(IndexSpecs.<Parcel, String>single("operationPending", String.class)
                .indexFunc(parcel -> Boolean.toString(parcel.auditPending())));
            indexes.add(IndexSpecs.<Parcel, String>multi("relatedCardIds", String.class)
                .unique(true).indexFunc(Parcel::relatedCardIds));
            indexes.add(IndexSpecs.<Parcel, String>single("spec.callsignId", String.class)
                .indexFunc(parcel -> parcel.getSpec().callsignId()));
            indexes.add(IndexSpecs.<Parcel, String>multi("callsignIds", String.class)
                .indexFunc(Parcel::callsignIds));
            indexes.add(IndexSpecs.<Parcel, String>multi("allCardIds", String.class)
                .indexFunc(Parcel::allCardIds));
            indexes.add(IndexSpecs.<Parcel, String>multi("spec.currentCardIds", String.class)
                .indexFunc(parcel -> parcel.getSpec().currentCardIds()));
            indexes.add(IndexSpecs.<Parcel, String>single("auditPending", String.class)
                .indexFunc(parcel -> Boolean.toString(parcel.auditPending())));
        });
        // Scheme registration synchronously rebuilds each index in Halo 2.23.2.
        // Re-establish an interrupted restore's maintenance hold before enabling normal business.
        backups.start();
        migrations.start();
        cardOperations.indexesReady();
        eqslOperations.indexesReady();
        paperMailOperations.indexesReady();
        teamMailOperations.indexesReady();
        receivedOperations.indexesReady();
        callsignOperations.indexesReady();
        qsoOperations.indexesReady();
        referenceOperations.indexesReady();
        applicationOperations.indexesReady();
        telemetryOperations.indexesReady();
        telemetryScheduler.start();
        invitationAccounts.start();
        eqslSends.start();
        applicationDeadlines.start();
        applicationFulfilment.start();
        imports.start();
        fills.start();
        cardBuilds.start();
        auditRetention.start();
    }

    @Override
    public void stop() {
        telemetryOperations.indexesStopped();
        telemetryScheduler.stop();
        invitationAccounts.stop();
        eqslSends.stop();
        applicationDeadlines.stop();
        applicationFulfilment.stop();
        migrations.stop();
        backups.stop();
        auditRetention.stop();
        cardBuilds.stop();
        fills.stop();
        imports.stop();
        cardOperations.indexesStopped();
        eqslOperations.indexesStopped();
        paperMailOperations.indexesStopped();
        teamMailOperations.indexesStopped();
        receivedOperations.indexesStopped();
        callsignOperations.indexesStopped();
        qsoOperations.indexesStopped();
        referenceOperations.indexesStopped();
        applicationOperations.indexesStopped();
        applicationEmailVerification.close();
        applicationRateLimits.close();
        unregisterIfRegistered(ApplicationSettings.class);
        unregisterIfRegistered(ApplicationSiteSettings.class);
        unregisterIfRegistered(CardApplication.class);
        unregisterIfRegistered(BureauProposal.class);
        unregisterIfRegistered(Parcel.class);
        unregisterIfRegistered(Card.class);
        unregisterIfRegistered(EyeballActivity.class);
        unregisterIfRegistered(EyeballExchange.class);
        unregisterIfRegistered(ReceivedItem.class);
        unregisterIfRegistered(DailyAudit.class);
        unregisterIfRegistered(AuditRetention.class);
        unregisterIfRegistered(CardDesign.class);
        unregisterIfRegistered(PrintTemplateBinding.class);
        unregisterIfRegistered(PrintConfiguration.class);
        unregisterIfRegistered(EqslTemplate.class);
        unregisterIfRegistered(EqslFont.class);
        unregisterIfRegistered(PaperMailNotice.class);
        unregisterIfRegistered(PaperMailSettings.class);
        unregisterIfRegistered(PaperMailSiteSettings.class);
        unregisterIfRegistered(TeamMailMessage.class);
        unregisterIfRegistered(TeamMailTemplate.class);
        unregisterIfRegistered(EqslMailTemplate.class);
        unregisterIfRegistered(QrzSettings.class);
        unregisterIfRegistered(EqslCard.class);
        unregisterIfRegistered(EqslSendTask.class);
        unregisterIfRegistered(EqslSendItem.class);
        unregisterIfRegistered(EqslSendAttempt.class);
        unregisterIfRegistered(CardDesignOrder.class);
        unregisterIfRegistered(Qso.class);
        unregisterIfRegistered(Bureau.class);
        unregisterIfRegistered(InvitationRegistration.class);
        unregisterIfRegistered(InvitationRevocationCommand.class);
        unregisterIfRegistered(RegistrationInvitation.class);
        unregisterIfRegistered(SelfProfileSettings.class);
        unregisterIfRegistered(ProfileClaim.class);
        unregisterIfRegistered(SharedProfile.class);
        unregisterIfRegistered(EquipmentModel.class);
        unregisterIfRegistered(EquipmentBrand.class);
        unregisterIfRegistered(Activity.class);
        unregisterIfRegistered(SharedContestPreset.class);
        unregisterIfRegistered(CallsignInstance.class);
        unregisterIfRegistered(CallsignGrant.class);
        unregisterIfRegistered(ImportEntry.class);
        unregisterIfRegistered(ImportBatch.class);
        unregisterIfRegistered(FillItem.class);
        unregisterIfRegistered(FillTask.class);
        unregisterIfRegistered(CardBuildItem.class);
        unregisterIfRegistered(CardBuildTask.class);
        unregisterIfRegistered(TelemetryReportLog.class);
        unregisterIfRegistered(TelemetrySettings.class);
        unregisterIfRegistered(BackupJob.class);
        unregisterIfRegistered(V2MigrationJob.class);
        unregisterIfRegistered(V2MigrationSourceRecord.class);
        unregisterIfRegistered(V2MigrationItem.class);
        synchronized (SchemeManager.class) {
            for (var source : V2SourceCatalog.entries()) {
                unregisterIfRegistered(source.type());
            }
        }
    }

    private void unregisterIfRegistered(Class<? extends Extension> type) {
        // Halo calls stop even when index initialization interrupted start before all schemes registered.
        schemes.fetch(GroupVersionKind.fromExtension(type))
            .filter(scheme -> scheme.type() == type).ifPresent(schemes::unregister);
    }
}
