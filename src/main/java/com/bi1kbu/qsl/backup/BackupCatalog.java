package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.application.ApplicationSettings;
import com.bi1kbu.qsl.telemetry.TelemetrySettings;
import com.bi1kbu.qsl.telemetry.TelemetryReportLog;
import com.bi1kbu.qsl.application.ApplicationSiteSettings;
import com.bi1kbu.qsl.application.BureauProposal;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.audit.AuditRetention;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.bulkfill.FillItem;
import com.bi1kbu.qsl.bulkfill.FillTask;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.SharedContestPreset;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardDesignOrder;
import com.bi1kbu.qsl.cardbuild.CardBuildItem;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import com.bi1kbu.qsl.eqsl.qrz.QrzSettings;
import com.bi1kbu.qsl.eqsl.render.EqslFont;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.send.EqslSendItem;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eyeball.EyeballActivity;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.importlog.ImportBatch;
import com.bi1kbu.qsl.importlog.ImportEntry;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.papermail.PaperMailNotice;
import com.bi1kbu.qsl.papermail.PaperMailSettings;
import com.bi1kbu.qsl.papermail.PaperMailSiteSettings;
import com.bi1kbu.qsl.printing.PrintConfiguration;
import com.bi1kbu.qsl.printing.PrintTemplateBinding;
import com.bi1kbu.qsl.teammail.TeamMailMessage;
import com.bi1kbu.qsl.teammail.TeamMailTemplate;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.EquipmentBrand;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.bi1kbu.qsl.reference.SharedProfile;
import com.bi1kbu.qsl.reference.ProfileClaim;
import com.bi1kbu.qsl.reference.SelfProfileSettings;
import com.bi1kbu.qsl.invitation.RegistrationInvitation;
import com.bi1kbu.qsl.invitation.InvitationRegistration;
import com.bi1kbu.qsl.invitation.InvitationRevocationCommand;
import com.bi1kbu.qsl.migration.V2MigrationItem;
import com.bi1kbu.qsl.migration.V2MigrationJob;
import com.bi1kbu.qsl.migration.V2MigrationSourceRecord;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GVK;

/** Explicit business-extension allowlist and its external dependencies. */
public final class BackupCatalog {
    private static final List<Class<? extends Extension>> BUSINESS_TYPES = List.of(
        ApplicationSettings.class, ApplicationSiteSettings.class, BureauProposal.class, CardApplication.class,
        CardBuildTask.class, CardBuildItem.class, FillTask.class, FillItem.class,
        ImportBatch.class, ImportEntry.class, AuditRetention.class, DailyAudit.class,
        Bureau.class, EquipmentBrand.class, EquipmentModel.class, SharedProfile.class, ProfileClaim.class, SelfProfileSettings.class,
        RegistrationInvitation.class, InvitationRegistration.class, InvitationRevocationCommand.class, CallsignGrant.class,
        CallsignInstance.class, Activity.class, SharedContestPreset.class, Qso.class, EqslFont.class,
        PrintConfiguration.class, EqslTemplate.class, EqslMailTemplate.class, QrzSettings.class,
        EqslCard.class, EqslSendTask.class, EqslSendItem.class, EqslSendAttempt.class, CardDesignOrder.class,
        CardDesign.class, PrintTemplateBinding.class, ReceivedItem.class, EyeballActivity.class, EyeballExchange.class,
        Card.class, Parcel.class, PaperMailSettings.class, PaperMailSiteSettings.class, PaperMailNotice.class,
        TeamMailTemplate.class, TeamMailMessage.class, TelemetrySettings.class, TelemetryReportLog.class);
    private static final List<Class<? extends Extension>> TYPES = java.util.stream.Stream.concat(
        BUSINESS_TYPES.stream(), java.util.stream.Stream.of(V2MigrationJob.class, V2MigrationSourceRecord.class,
            V2MigrationItem.class)).toList();

    private BackupCatalog() { }

    public static List<Class<? extends Extension>> types() { return TYPES; }
    /** Migration's own previews/archives must not make its otherwise empty business target nonempty. */
    public static List<Class<? extends Extension>> businessTypes() { return BUSINESS_TYPES; }

    public static Class<? extends Extension> byKind(String kind) {
        return TYPES.stream().filter(type -> type.getAnnotation(GVK.class).kind().equals(kind)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown backup kind: " + kind));
    }

    public static String kind(Class<? extends Extension> type) {
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("Unknown backup type: " + type);
        }
        return type.getAnnotation(GVK.class).kind();
    }

    /** QRZ credentials stay with the host; telemetry identity has a separate, explicitly bounded backup adapter. */
    public static Extension exportValue(Extension value) {
        if (value instanceof QrzSettings settings) {
            var copy = run.halo.app.infra.utils.JsonUtils.jsonToObject(
                run.halo.app.infra.utils.JsonUtils.objectToJson(settings), QrzSettings.class);
            copy.clearCredentialReferences();
            return copy;
        }
        return value;
    }

    public static Set<String> collectAttachmentNames(Extension extension) {
        Objects.requireNonNull(extension);
        Set<String> names = new LinkedHashSet<>();
        if (extension instanceof CardBuildTask task) {
            addStockImage(names, Objects.requireNonNull(task.getSpec(), "Build task spec").stock());
            addStockImage(names, task.getAdoptedStock());
        } else if (extension instanceof CardDesign design) {
            design.imagesForRetention().forEach(image -> names.add(requiredName(image.attachmentName())));
        } else if (extension instanceof EqslTemplate template) {
            template.imagesForRetention().forEach(image -> names.add(requiredName(image.attachmentName())));
        } else if (extension instanceof EqslCard card) {
            card.imagesForRetention().forEach(image -> names.add(requiredName(image.attachmentName())));
        } else if (extension instanceof EqslSendTask task) {
            task.imagesForRetention().forEach(image -> names.add(requiredName(image.attachmentName())));
        } else if (extension instanceof EqslSendAttempt attempt) {
            attempt.imagesForRetention().forEach(image -> names.add(requiredName(image.attachmentName())));
        } else if (extension instanceof Card card) {
            card.imagesForRetention().forEach(image -> names.add(requiredName(image.attachmentName())));
        } else if (extension instanceof ReceivedItem received) {
            Objects.requireNonNull(received.getImages(), "Received images").forEach(
                image -> names.add(requiredName(Objects.requireNonNull(image).attachmentName())));
            Objects.requireNonNull(received.getImageHistory(), "Received image history").forEach(
                image -> names.add(requiredName(Objects.requireNonNull(image).attachmentName())));
        } else if (extension instanceof ImportBatch batch) {
            String name = Objects.requireNonNull(batch.getSpec(), "Import spec").attachmentName();
            if (name != null) names.add(requiredName(name));
        } else if (extension instanceof V2MigrationJob migration && migration.getAttachments() != null) {
            migration.getAttachments().files().forEach(file -> names.add(requiredName(file.attachmentName())));
        }
        return Set.copyOf(names);
    }

    private static void addStockImage(Set<String> names, CardBuildTask.StockSnapshot stock) {
        if (stock != null) {
            var image = Objects.requireNonNull(stock.design(), "Stock design").image();
            if (image != null) {
                names.add(requiredName(image.attachmentName()));
            }
        }
    }

    private static String requiredName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Missing attachment name");
        }
        return name;
    }

    public record AccountBinding(String username, Instant accountCreatedAt) { }

    public static List<AccountBinding> currentAccountBindings(Extension extension) {
        Objects.requireNonNull(extension);
        if (extension instanceof CallsignInstance instance) {
            var spec = Objects.requireNonNull(instance.getSpec(), "Callsign spec");
            return List.of(new AccountBinding(spec.ownerUsername(), spec.ownerAccountCreatedAt()));
        }
        if (extension instanceof CallsignGrant grant) {
            var spec = Objects.requireNonNull(grant.getSpec(), "Grant spec");
            if (spec.active()) {
                return List.of(new AccountBinding(spec.username(), spec.accountCreatedAt()));
            }
        }
        return List.of();
    }
}
