package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class SelfProfileSettingsServiceTest extends ProfileClaimFixture {
    @Test void signedInUsersReadOnlyMailboxAndOnlySuperuserMaintainsIt() {
        assertThat(settings.publicSettings(alice).block().reviewEmail()).isEqualTo("review@example.test");
        assertThatThrownBy(() -> settings.get(alice).block()).hasMessageContaining("403");
        assertThatThrownBy(() -> settings.update(manager, new SelfProfileModels.SettingsInput(1L, "changed@example.test")).block()).hasMessageContaining("403");
        var changed = settings.update(superuser, new SelfProfileModels.SettingsInput(1L, "changed@example.test")).block();
        assertThat(changed.reviewEmail()).isEqualTo("changed@example.test"); assertThat(changed.auditPending()).isFalse();
        assertThat(events.values()).singleElement().satisfies(event -> assertThat(event.actor()).isEqualTo("root"));
    }
    @Test void missingSettingsHaveNoFabricatedMailboxAndBlockNewClaims() {
        objects.remove(SelfProfileSettings.NAME);
        assertThat(settings.publicSettings(alice).block().configured()).isFalse();
        assertThat(settings.get(superuser).block().version()).isZero();
        assertThatThrownBy(() -> apply(alice, "BI1KBU")).hasMessageContaining("503");
        assertThat(settings.update(superuser, new SelfProfileModels.SettingsInput(0L, "first@example.test")).block().reviewEmail()).isEqualTo("first@example.test");
        assertThat(apply(alice, "BI1KBU").reviewEmail()).isEqualTo("first@example.test");
    }
    @Test void mailboxValidationStaleVersionsAndNoOpDoNotWrite() {
        assertThatThrownBy(() -> settings.update(superuser, new SelfProfileModels.SettingsInput(1L, "bad")).block()).hasMessageContaining("400");
        assertThatThrownBy(() -> settings.update(superuser, new SelfProfileModels.SettingsInput(1L, "a@example.test,b@example.test")).block()).hasMessageContaining("400");
        assertThatThrownBy(() -> settings.update(superuser, new SelfProfileModels.SettingsInput(0L, "a@example.test")).block()).hasMessageContaining("409");
        assertThat(settings.update(superuser, new SelfProfileModels.SettingsInput(1L, "review@example.test")).block().version()).isEqualTo(1L);
        assertThat(events).isEmpty();
    }
    @Test void failedAuditPreservesNewMailboxAndCanBeCompletedWithoutRepeatingEdit() {
        failAuditAction = "UPDATE"; failAuditResource = "SelfProfileSettings";
        assertThatThrownBy(() -> settings.update(superuser, new SelfProfileModels.SettingsInput(1L, "changed@example.test")).block()).hasMessageContaining("503");
        var pending = settings.get(superuser).block(); assertThat(pending.reviewEmail()).isEqualTo("changed@example.test"); assertThat(pending.auditPending()).isTrue();
        assertThatThrownBy(() -> settings.update(superuser, new SelfProfileModels.SettingsInput(pending.version(), "other@example.test")).block()).hasMessageContaining("409");
        failAuditAction = null; assertThat(settings.retryAudit(superuser).block().auditPending()).isFalse();
        assertThat(events).hasSize(1);
    }
}
