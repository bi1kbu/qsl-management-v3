package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.Unstructured;

class V2SourceCatalogTest {
    @Test
    void listsSourceIdentitiesExcludingUnmigratedOldAudit() {
        assertThat(V2SourceCatalog.entries()).extracting(entry -> entry.kind() + "/" + entry.plural())
            .containsExactly(
                "AddressBookEntry/address-book-entries",
                "BureauEntry/bureau-entries",
                "CardRecord/card-records",
                "EquipmentCatalogEntry/equipment-catalog-entries",
                "ExchangeRequest/exchange-requests",
                "ImportExportJob/import-export-jobs",
                "OfflineActivity/offline-activities",
                "OfflineExchangeCard/offline-exchange-cards",
                "QslCardRequest/qsl-card-requests",
                "QslCardRequestQsoReservation/qsl-card-request-qso-reservations",
                "QslMigrationState/qsl-migration-states",
                "QsoRecord/qso-records",
                "ReceiveRecord/receive-records",
                "StationCard/station-cards",
                "StationEquipment/station-equipments",
                "StationProfile/station-profiles",
                "SystemSetting/system-settings");
        for (var entry : V2SourceCatalog.entries()) {
            var annotation = entry.type().getAnnotation(GVK.class);
            assertThat(annotation.group()).isEqualTo("qsl-management.bi1kbu.com");
            assertThat(annotation.version()).isEqualTo("v1alpha1");
            assertThat(annotation.kind()).isEqualTo(entry.kind());
            assertThat(annotation.plural()).isEqualTo(entry.plural());
            assertThat(annotation.singular()).isEqualTo(entry.singular());
            assertThat(GroupVersionKind.fromExtension(entry.type())).isEqualTo(entry.gvk());
            assertThat(V2SourceCatalog.byKind(entry.kind())).isSameAs(entry);
        }
        assertThatThrownBy(() -> V2SourceCatalog.byKind("QslAuditLog"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsupported");
        assertThatThrownBy(() -> V2SourceCatalog.byKind("Qso"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsupported");
    }

    @Test
    void sourceModelsRetainUnspecifiedNestedSpecAndStatusFields() throws Exception {
        String json = """
            {
              "apiVersion": "qsl-management.bi1kbu.com/v1alpha1",
              "kind": "QsoRecord",
              "metadata": {"name": "synthetic"},
              "spec": {"future": {"text": " 中文原文 ", "flags": [true, false, null], "missing": null}, "unknown": null},
              "status": {"custom": ["one", {"nested": 2}]}
            }
            """;
        var expected = Unstructured.OBJECT_MAPPER.readTree(json);
        for (var entry : V2SourceCatalog.entries()) {
            var typed = Unstructured.OBJECT_MAPPER.readValue(json.replace("QsoRecord", entry.kind()), entry.type());
            var roundTrip = Unstructured.OBJECT_MAPPER.valueToTree(typed);
            assertThat(roundTrip.get("spec")).isEqualTo(expected.get("spec"));
            assertThat(roundTrip.get("status")).isEqualTo(expected.get("status"));
        }
    }

    @Test
    void conflictingSchemeFailsBeforeAnyRegistrationAndIsNeverReplaced() {
        var schemes = mock(SchemeManager.class);
        when(schemes.fetch(any(GroupVersionKind.class))).thenReturn(Optional.empty());
        var existing = Scheme.buildFromType(OtherSystemSetting.class);
        when(schemes.fetch(V2SourceCatalog.byKind("SystemSetting").gvk())).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> V2SourceCatalog.register(schemes))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("SystemSetting");
        verify(schemes, never()).register(any(Class.class));
        verify(schemes, never()).unregister(any());
    }

    @Test
    void matchingRegisteredTypesAreNotReplaced() {
        var schemes = mock(SchemeManager.class);
        when(schemes.fetch(any(GroupVersionKind.class))).thenAnswer(invocation -> {
            GroupVersionKind gvk = invocation.getArgument(0);
            return Optional.of(Scheme.buildFromType(V2SourceCatalog.byKind(gvk.kind()).type()));
        });

        V2SourceCatalog.register(schemes);

        verify(schemes, never()).register(any(Class.class));
        verify(schemes, never()).unregister(any());
    }

    @Test
    void registrationFailureIsNotHiddenOrCompensatedByUnregisteringOtherSchemes() {
        var schemes = mock(SchemeManager.class);
        when(schemes.fetch(any(GroupVersionKind.class))).thenReturn(Optional.empty());
        var failure = new IllegalStateException("index initialization failed");
        doThrow(failure).when(schemes).register(V2SourceCatalog.AddressBookEntry.class);

        assertThatThrownBy(() -> V2SourceCatalog.register(schemes)).isSameAs(failure);
        verify(schemes, never()).register(V2SourceCatalog.BureauEntry.class);
        verify(schemes, never()).unregister(any());
    }

    @GVK(group = V2SourceCatalog.GROUP, version = V2SourceCatalog.VERSION, kind = "SystemSetting",
        plural = "system-settings", singular = "system-setting")
    public static final class OtherSystemSetting extends AbstractExtension { }
}
