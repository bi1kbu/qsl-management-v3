package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.audit.AuditRetention;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.bulkfill.FillItem;
import com.bi1kbu.qsl.bulkfill.FillTask;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignGrant;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardBatch;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardDesignOrder;
import com.bi1kbu.qsl.cardbuild.CardBuildItem;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.importlog.ImportBatch;
import com.bi1kbu.qsl.importlog.ImportEntry;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.bi1kbu.qsl.reference.SharedProfile;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GVK;

/** Explicit business-extension allowlist and its external dependencies. */
public final class BackupCatalog {
    private static final List<Class<? extends Extension>> TYPES = List.of(
        CardBuildTask.class, CardBuildItem.class, FillTask.class, FillItem.class,
        ImportBatch.class, ImportEntry.class, AuditRetention.class, DailyAudit.class,
        Bureau.class, EquipmentModel.class, SharedProfile.class, CallsignGrant.class,
        CallsignInstance.class, Activity.class, Qso.class, CardDesignOrder.class,
        CardDesign.class, CardBatch.class, ReceivedItem.class, EyeballExchange.class,
        Card.class, Parcel.class);

    private BackupCatalog() { }

    public static List<Class<? extends Extension>> types() { return TYPES; }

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

    public static Set<String> collectAttachmentNames(Extension extension) {
        Objects.requireNonNull(extension);
        Set<String> names = new LinkedHashSet<>();
        if (extension instanceof CardBuildTask task) {
            addStockImage(names, Objects.requireNonNull(task.getSpec(), "Build task spec").stock());
            addStockImage(names, task.getAdoptedStock());
        } else if (extension instanceof CardDesign design) {
            design.imagesForRetention().forEach(image -> names.add(requiredName(image.attachmentName())));
        } else if (extension instanceof Card card && card.getImage() != null) {
            names.add(requiredName(card.getImage().attachmentName()));
        } else if (extension instanceof ReceivedItem received) {
            Objects.requireNonNull(received.getImages(), "Received images").forEach(
                image -> names.add(requiredName(Objects.requireNonNull(image).attachmentName())));
            Objects.requireNonNull(received.getImageHistory(), "Received image history").forEach(
                image -> names.add(requiredName(Objects.requireNonNull(image).attachmentName())));
        } else if (extension instanceof ImportBatch batch) {
            names.add(requiredName(Objects.requireNonNull(batch.getSpec(), "Import spec").attachmentName()));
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
