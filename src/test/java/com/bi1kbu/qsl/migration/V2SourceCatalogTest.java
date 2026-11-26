package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.pf4j.DefaultPluginDescriptor;
import org.pf4j.PluginClassLoader;
import org.pf4j.PluginManager;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.Extension;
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
    void replacesKnownOldSchemeOnlyAfterItsPluginLoaderHasClosed() throws Exception {
        try (var loader = oldPluginLoader()) {
            var old = oldAddressBookScheme(loader);
            loader.close();
            var schemes = withOldAddressBook(old);

            V2SourceCatalog.register(schemes);

            var order = inOrder(schemes);
            order.verify(schemes).unregister(old);
            order.verify(schemes).register(V2SourceCatalog.AddressBookEntry.class);
            for (var entry : V2SourceCatalog.entries()) {
                verify(schemes).register(entry.type());
            }
        }
    }

    @Test
    void doesNotTakeOverAnOldSchemeWhosePluginLoaderIsStillOpen() throws Exception {
        try (var loader = oldPluginLoader()) {
            var schemes = withOldAddressBook(oldAddressBookScheme(loader));

            assertAddressBookConflict(schemes);
        }
    }

    @Test
    void matchingOldBinaryNameOutsideAPf4jLoaderIsNotEnoughToReplaceIt() {
        var schemes = withOldAddressBook(Scheme.buildFromType(
            com.bi1kbu.qslmanagement.extension.model.AddressBookEntry.class));

        assertAddressBookConflict(schemes);
    }

    @ParameterizedTest
    @CsvSource({
        "other.group,v1alpha1,AddressBookEntry,address-book-entries,address-book-entry",
        "qsl-management.bi1kbu.com,v2,AddressBookEntry,address-book-entries,address-book-entry",
        "qsl-management.bi1kbu.com,v1alpha1,OtherKind,address-book-entries,address-book-entry",
        "qsl-management.bi1kbu.com,v1alpha1,AddressBookEntry,other-plural,address-book-entry",
        "qsl-management.bi1kbu.com,v1alpha1,AddressBookEntry,address-book-entries,other-singular"
    })
    void closedOldLoaderDoesNotPermitDifferentSchemeIdentities(
        String group, String version, String kind, String plural, String singular) throws Exception {
        try (var loader = oldPluginLoader()) {
            var old = oldAddressBookScheme(loader);
            loader.close();
            var different = new Scheme(old.type(), new GroupVersionKind(group, version, kind),
                plural, singular, old.openApiSchema());

            assertAddressBookConflict(withOldAddressBook(different));
        }
    }

    @Test
    void laterUnknownSchemePreventsAnyEarlierOldSchemeTakeover() throws Exception {
        try (var loader = oldPluginLoader()) {
            var schemes = withOldAddressBook(oldAddressBookScheme(loader));
            var unknownType = loader.loadClass(OtherSystemSetting.class.getName()).asSubclass(Extension.class);
            assertThat(unknownType.getClassLoader()).isSameAs(loader);
            var unknown = Scheme.buildFromType(unknownType);
            when(schemes.fetch(V2SourceCatalog.byKind("SystemSetting").gvk()))
                .thenReturn(Optional.of(unknown));
            loader.close();

            assertThatThrownBy(() -> V2SourceCatalog.register(schemes))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("SystemSetting");
            verify(schemes, never()).register(any(Class.class));
            verify(schemes, never()).unregister(any());
        }
    }

    @Test
    void failureRemovingAnOldSchemeIsExposedWithoutRegisteringReplacements() throws Exception {
        try (var loader = oldPluginLoader()) {
            var old = oldAddressBookScheme(loader);
            loader.close();
            var schemes = withOldAddressBook(old);
            var failure = new IllegalStateException("index close failed");
            doThrow(failure).when(schemes).unregister(old);

            assertThatThrownBy(() -> V2SourceCatalog.register(schemes)).isSameAs(failure);
            verify(schemes, never()).register(any(Class.class));
        }
    }

    private static PluginClassLoader oldPluginLoader() {
        var descriptor = new DefaultPluginDescriptor("qsl-management", "old QSL", "old.Plugin",
            "2.3.35", "*", "bi1kbu", "GPL-3.0");
        var loader = new PluginClassLoader(mock(PluginManager.class), descriptor,
            V2SourceCatalogTest.class.getClassLoader());
        loader.addURL(V2SourceCatalogTest.class.getProtectionDomain().getCodeSource().getLocation());
        return loader;
    }

    private static Scheme oldAddressBookScheme(PluginClassLoader loader) throws Exception {
        var type = loader.loadClass("com.bi1kbu.qslmanagement.extension.model.AddressBookEntry")
            .asSubclass(Extension.class);
        assertThat(type.getClassLoader()).isSameAs(loader);
        return Scheme.buildFromType(type);
    }

    private static SchemeManager withOldAddressBook(Scheme old) {
        var schemes = mock(SchemeManager.class);
        when(schemes.fetch(any(GroupVersionKind.class))).thenReturn(Optional.empty());
        when(schemes.fetch(V2SourceCatalog.byKind("AddressBookEntry").gvk())).thenReturn(Optional.of(old));
        return schemes;
    }

    private static void assertAddressBookConflict(SchemeManager schemes) {
        assertThatThrownBy(() -> V2SourceCatalog.register(schemes))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("AddressBookEntry");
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
