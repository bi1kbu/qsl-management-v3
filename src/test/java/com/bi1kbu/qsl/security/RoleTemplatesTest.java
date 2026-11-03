package com.bi1kbu.qsl.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class RoleTemplatesTest {
    @Test
    void callsignAdminInheritsOperatorUsingNativeDependency() throws IOException {
        var roles = templates();
        var admin = roles.get(0);
        var metadata = (Map<?, ?>) admin.get("metadata");
        var annotations = (Map<?, ?>) metadata.get("annotations");
        assertThat(metadata.get("name")).isEqualTo(AccessControl.CALLSIGN_ADMIN_ROLE);
        assertThat(annotations.get("rbac.authorization.halo.run/dependencies"))
            .isEqualTo("[\"qsl-management-operator\"]");
        assertThat(annotations.get("rbac.authorization.halo.run/ui-permissions"))
            .isEqualTo("[\"plugin:qsl-management:use\"]");
        assertThat(allows(admin, "instances", "create")).isTrue();
        assertThat(allows(admin, "instances/complete", "create")).isTrue();
        assertThat(allows(admin, "instances/audit", "get")).isTrue();
        assertThat(allows(admin, "instances/audit/view", "get")).isTrue();
        assertThat(allows(admin, "instances/audit/detail", "get")).isTrue();
        assertThat(allows(admin, "instances/grants", "update")).isTrue();
        assertThat(allows(admin, "instances/grants/revoke", "create")).isTrue();
        assertThat(allows(admin, "instances/grants/retry-audit", "create")).isTrue();
        assertThat(allows(admin, "instances/grant-target", "create")).isTrue();
    }

    @Test
    void operatorGetsBusinessEntryWithoutCreationAuditOrGrantManagement() throws IOException {
        var operator = templates().get(1);
        assertThat(((Map<?, ?>) operator.get("metadata")).get("name"))
            .isEqualTo(AccessControl.OPERATOR_ROLE);
        assertThat(allows(operator, "instances", "list")).isTrue();
        assertThat(allows(operator, "instances/audit/view", "get")).isFalse();
        assertThat(allows(operator, "instances/audit/detail", "get")).isFalse();
        assertThat(allows(operator, "instances/stock-summary", "get")).isTrue();
        assertThat(allows(operator, "instances/stock-summary", "create")).isFalse();
        assertThat(allows(operator, "instances/qsos", "create")).isTrue();
        // Halo classifies /instances/{id}/exports/{action} as instances/exports.
        assertThat(allows(operator, "instances/exports", "create")).isTrue();
        assertThat(allows(operator, "instances/cards", "update")).isTrue();
        assertThat(allows(operator, "instances/cards/qsos", "update")).isTrue();
        assertThat(allows(operator, "instances/cards/note", "get")).isTrue();
        assertThat(allows(operator, "instances/cards/note", "update")).isTrue();
        for (var resource : List.of("instances/card-builds", "instances/card-builds/items")) {
            assertThat(allows(operator, resource, "get")).as(resource).isTrue();
        }
        for (var resource : List.of("instances/card-builds", "instances/card-builds/confirm",
            "instances/card-builds/continue")) {
            assertThat(allows(operator, resource, "create")).as(resource).isTrue();
        }
        for (var resource : List.of("instances/carddesigns", "instances/cardbatches", "instances/carddesign-order")) {
            assertThat(allows(operator, resource, "update")).as(resource).isTrue();
        }
        for (var resource : List.of("instances/carddesigns/soft-delete", "instances/cardbatches/soft-delete")) {
            assertThat(allows(operator, resource, "create")).as(resource).isTrue();
        }
        assertThat(allows(operator, "instances/carddesign-order", "get")).isTrue();
        for (var resource : List.of("instances", "instances/complete", "instances/audit",
            "instances/audit-pending", "instances/grants", "instances/grant-target")) {
            assertThat(allows(operator, resource, "create")).as(resource).isFalse();
        }
        assertThat(allows(operator, "instances/audit", "get")).isFalse();
        assertThat(allows(operator, "instances/grants", "list")).isFalse();
    }

    @Test
    void receiptStaysAnonymousWithoutPrivateOrNativeUserAccess() throws IOException {
        var roles = templates();
        var receipt = roles.get(2);
        var labels = (Map<?, ?>) ((Map<?, ?>) receipt.get("metadata")).get("labels");
        assertThat(labels.get("rbac.authorization.halo.run/aggregate-to-anonymous"))
            .isEqualTo("true");
        assertThat(allows(receipt, "receipt", "get")).isTrue();
        for (var role : roles) {
            for (var value : (List<?>) role.get("rules")) {
                var rule = (Map<?, ?>) value;
                assertThat(rule.get("apiGroups")).isNotEqualTo(List.of("qsl.halo.run"));
                if (rule.get("resources") instanceof List<?> resources) {
                    assertThat(resources.stream().map(Object::toString))
                        .noneMatch(resource -> resource.startsWith("users"));
                }
            }
        }
        assertThat(allows(receipt, "instances", "list")).isFalse();
    }

    private static List<Map<?, ?>> templates() throws IOException {
        try (var input = RoleTemplatesTest.class.getResourceAsStream("/extensions/qsl-roles.yaml")) {
            assertThat(input).isNotNull();
            var roles = new java.util.ArrayList<Map<?, ?>>();
            new Yaml().loadAll(input).forEach(value -> roles.add((Map<?, ?>) value));
            return roles;
        }
    }

    private static boolean allows(Map<?, ?> role, String resource, String verb) {
        return ((List<?>) role.get("rules")).stream().map(value -> (Map<?, ?>) value)
            .anyMatch(rule -> rule.get("resources") instanceof List<?> resources
                && resources.contains(resource) && ((List<?>) rule.get("verbs")).contains(verb));
    }
}
