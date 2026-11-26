package com.bi1kbu.qsl.migration;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.pf4j.PluginClassLoader;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;

/** Explicit source identities for the 2.3.35 data format; registration is opt-in. */
public final class V2SourceCatalog {
    public static final String GROUP = "qsl-management.bi1kbu.com";
    public static final String VERSION = "v1alpha1";

    private static final List<SourceType> ENTRIES = List.of(
        new SourceType(AddressBookEntry.class, "AddressBookEntry", "address-book-entries", "address-book-entry"),
        new SourceType(BureauEntry.class, "BureauEntry", "bureau-entries", "bureau-entry"),
        new SourceType(CardRecord.class, "CardRecord", "card-records", "card-record"),
        new SourceType(EquipmentCatalogEntry.class, "EquipmentCatalogEntry", "equipment-catalog-entries", "equipment-catalog-entry"),
        new SourceType(ExchangeRequest.class, "ExchangeRequest", "exchange-requests", "exchange-request"),
        new SourceType(ImportExportJob.class, "ImportExportJob", "import-export-jobs", "import-export-job"),
        new SourceType(OfflineActivity.class, "OfflineActivity", "offline-activities", "offline-activity"),
        new SourceType(OfflineExchangeCard.class, "OfflineExchangeCard", "offline-exchange-cards", "offline-exchange-card"),
        new SourceType(QslCardRequest.class, "QslCardRequest", "qsl-card-requests", "qsl-card-request"),
        new SourceType(QslCardRequestQsoReservation.class, "QslCardRequestQsoReservation", "qsl-card-request-qso-reservations", "qsl-card-request-qso-reservation"),
        new SourceType(QslMigrationState.class, "QslMigrationState", "qsl-migration-states", "qsl-migration-state"),
        new SourceType(QsoRecord.class, "QsoRecord", "qso-records", "qso-record"),
        new SourceType(ReceiveRecord.class, "ReceiveRecord", "receive-records", "receive-record"),
        new SourceType(StationCard.class, "StationCard", "station-cards", "station-card"),
        new SourceType(StationEquipment.class, "StationEquipment", "station-equipments", "station-equipment"),
        new SourceType(StationProfile.class, "StationProfile", "station-profiles", "station-profile"),
        new SourceType(SystemSetting.class, "SystemSetting", "system-settings", "system-setting"));

    private V2SourceCatalog() { }

    public static List<SourceType> entries() { return ENTRIES; }

    public static SourceType byKind(String kind) {
        return ENTRIES.stream().filter(entry -> entry.kind().equals(kind)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unsupported 2.3.35 source kind: " + kind));
    }

    /**
     * Halo retains the 2.3.35 registrar's Schemes after hot upgrade because its stop method does
     * not unregister them. Only known old models whose defining plugin loader has closed may be
     * replaced; preflight every identity before changing any registration.
     */
    public static void register(SchemeManager schemes) {
        var missing = new ArrayList<SourceType>();
        var obsolete = new HashMap<SourceType, Scheme>();
        for (var entry : ENTRIES) {
            var existing = schemes.fetch(entry.gvk());
            if (existing.isEmpty()) {
                missing.add(entry);
            } else if (existing.get().type() != entry.type()) {
                var scheme = existing.get();
                if (!isUnloadedV2Scheme(scheme, entry)) {
                    throw new IllegalStateException("2.3.35 source Scheme already has another type: " + entry.kind());
                }
                obsolete.put(entry, scheme);
                missing.add(entry);
            }
        }
        for (var entry : missing) {
            var previous = obsolete.get(entry);
            if (previous != null) {
                // Scheme removal drops only runtime indices/routes; source Extension data stays intact.
                schemes.unregister(previous);
            }
            schemes.register(entry.type());
        }
    }

    private static boolean isUnloadedV2Scheme(Scheme scheme, SourceType entry) {
        return scheme.type().getName().equals("com.bi1kbu.qslmanagement.extension.model." + entry.kind())
            && scheme.groupVersionKind().equals(entry.gvk())
            && scheme.plural().equals(entry.plural())
            && scheme.singular().equals(entry.singular())
            && scheme.type().getClassLoader() instanceof PluginClassLoader loader
            && loader.isClosed();
    }

    public record SourceType(Class<? extends SourceExtension> type, String kind,
                             String plural, String singular) {
        public GroupVersionKind gvk() { return new GroupVersionKind(GROUP, VERSION, kind); }
    }

    /**
     * These models only support Scheme indexing and name enumeration. Business reads use
     * Unstructured so the original fields and metadata never pass through a reduced source model.
     */
    public abstract static class SourceExtension extends AbstractExtension {
        private JsonNode spec;
        private JsonNode status;

        public JsonNode getSpec() { return spec; }
        public void setSpec(JsonNode spec) { this.spec = spec; }
        public JsonNode getStatus() { return status; }
        public void setStatus(JsonNode status) { this.status = status; }
    }

    @GVK(group = GROUP, version = VERSION, kind = "AddressBookEntry",
        plural = "address-book-entries", singular = "address-book-entry")
    public static final class AddressBookEntry extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "BureauEntry",
        plural = "bureau-entries", singular = "bureau-entry")
    public static final class BureauEntry extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "CardRecord",
        plural = "card-records", singular = "card-record")
    public static final class CardRecord extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "EquipmentCatalogEntry",
        plural = "equipment-catalog-entries", singular = "equipment-catalog-entry")
    public static final class EquipmentCatalogEntry extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "ExchangeRequest",
        plural = "exchange-requests", singular = "exchange-request")
    public static final class ExchangeRequest extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "ImportExportJob",
        plural = "import-export-jobs", singular = "import-export-job")
    public static final class ImportExportJob extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "OfflineActivity",
        plural = "offline-activities", singular = "offline-activity")
    public static final class OfflineActivity extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "OfflineExchangeCard",
        plural = "offline-exchange-cards", singular = "offline-exchange-card")
    public static final class OfflineExchangeCard extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "QslCardRequest",
        plural = "qsl-card-requests", singular = "qsl-card-request")
    public static final class QslCardRequest extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "QslCardRequestQsoReservation",
        plural = "qsl-card-request-qso-reservations", singular = "qsl-card-request-qso-reservation")
    public static final class QslCardRequestQsoReservation extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "QslMigrationState",
        plural = "qsl-migration-states", singular = "qsl-migration-state")
    public static final class QslMigrationState extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "QsoRecord",
        plural = "qso-records", singular = "qso-record")
    public static final class QsoRecord extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "ReceiveRecord",
        plural = "receive-records", singular = "receive-record")
    public static final class ReceiveRecord extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "StationCard",
        plural = "station-cards", singular = "station-card")
    public static final class StationCard extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "StationEquipment",
        plural = "station-equipments", singular = "station-equipment")
    public static final class StationEquipment extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "StationProfile",
        plural = "station-profiles", singular = "station-profile")
    public static final class StationProfile extends SourceExtension { }

    @GVK(group = GROUP, version = VERSION, kind = "SystemSetting",
        plural = "system-settings", singular = "system-setting")
    public static final class SystemSetting extends SourceExtension { }
}
