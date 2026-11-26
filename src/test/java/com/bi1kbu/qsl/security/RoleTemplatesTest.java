package com.bi1kbu.qsl.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
            .isEqualTo("[\"plugin:qsl-management:use\", \"plugin:qsl-management:claim-review\"]");
        assertThat(allows(admin, "profile-claims", "list")).isTrue();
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
        assertThat(allows(operator, "profile-claims", "list")).isFalse();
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
        // Native routing exposes the entry; each action still rechecks its current P03 authority.
        for (var resource : List.of("instances/cards/postal-receipt", "instances/cards/postal-recall",
            "instances/cards/cancel-postal-recall")) {
            assertThat(allows(operator, resource, "create")).as(resource).isTrue();
            assertThat(allows(templates().get(2), resource, "create")).as(resource).isFalse();
        }
        for (var resource : List.of("instances/card-builds", "instances/card-builds/items")) {
            assertThat(allows(operator, resource, "get")).as(resource).isTrue();
        }
        for (var resource : List.of("instances/card-builds", "instances/card-builds/confirm",
            "instances/card-builds/continue")) {
            assertThat(allows(operator, resource, "create")).as(resource).isTrue();
        }
        for (var resource : List.of("instances/carddesigns", "instances/carddesign-order")) {
            assertThat(allows(operator, resource, "update")).as(resource).isTrue();
        }
        for (var resource : List.of("instances/carddesigns/soft-delete")) {
            assertThat(allows(operator, resource, "create")).as(resource).isTrue();
        }
        assertThat(allows(operator, "instances/carddesign-order", "get")).isTrue();
        for (var verb : List.of("get", "list", "create", "update", "delete")) {
            assertThat(allows(operator, "instances/cardbatches", verb)).isFalse();
            assertThat(allows(operator, "instances/cardbatches/soft-delete", verb)).isFalse();
        }
        for (var resource : List.of("instances", "instances/complete", "instances/audit",
            "instances/audit-pending", "instances/grants", "instances/grant-target")) {
            assertThat(allows(operator, resource, "create")).as(resource).isFalse();
        }
        assertThat(allows(operator, "instances/audit", "get")).isFalse();
        assertThat(allows(operator, "instances/grants", "list")).isFalse();
    }

    @Test
    void electronicTemplateEntriesDoNotExposeGenericExtensionWritesOrAnonymousAccess() throws IOException {
        var roles = templates();
        var operator = roles.get(1);
        for (var verb : List.of("get", "list", "create", "update")) {
            assertThat(allows(operator, "instances/eqsl-templates", verb)).isTrue();
        }
        assertThat(allows(operator, "instances/eqsl-templates", "delete")).isFalse();
        assertThat(allows(operator, "instances/eqsl-templates/retry-audit", "create")).isTrue();
        for (var resource : List.of("eqsl-template-options")) {
            assertThat(allows(operator, resource, "get")).isTrue();
            assertThat(allows(operator, resource, "create")).isFalse();
        }
        for (var role : roles) {
            var metadata = (Map<?, ?>) role.get("metadata");
            var labels = (Map<?, ?>) metadata.get("labels");
            if (labels != null && "true".equals(labels.get("rbac.authorization.halo.run/aggregate-to-anonymous"))) {
                for (var resource : List.of("instances/eqsl-templates", "eqsl-template-options")) {
                    assertThat(allows(role, resource, "get")).as(resource).isFalse();
                    assertThat(allows(role, resource, "create")).as(resource).isFalse();
                }
            }
        }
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

    @ParameterizedTest
    @ValueSource(strings = {"send", "verify"})
    void publicEmailVerificationUsesOnlyTheNamedNativeSubresourceCreateRule(String action) throws IOException {
        var role = templates().stream()
            .filter(value -> "qsl-management-public-applications".equals(((Map<?, ?>) value.get("metadata")).get("name")))
            .findFirst().orElseThrow();
        // Halo RequestInfoFactory: POST /public-applications/email/{action} is a resource request,
        // with name=email and subresource=action. Unlike /public-applications/entry, an exact
        // nonResourceURL cannot authorize this path (Halo v2.23.2 RequestInfoFactory).
        var rules = ((List<?>) role.get("rules")).stream().map(value -> (Map<?, ?>) value).toList();
        var matching = rules.stream().filter(rule -> rule.get("resources") instanceof List<?> resources
            && resources.contains("public-applications/" + action)).toList();
        assertThat(matching).singleElement().satisfies(rule -> {
            assertThat(rule.get("apiGroups")).isEqualTo(List.of("api.qsl.halo.run"));
            assertThat(rule.get("resourceNames")).isEqualTo(List.of("email"));
            assertThat(rule.get("verbs")).isEqualTo(List.of("create"));
            assertThat(rule.get("nonResourceURLs")).isNull();
        });
        assertThat(rules.stream().filter(rule -> rule.get("nonResourceURLs") instanceof List<?>)
            .flatMap(rule -> ((List<?>) rule.get("nonResourceURLs")).stream()).map(Object::toString))
            .noneMatch(path -> path.endsWith("/public-applications/email/" + action));
        assertThat(allows(role, "public-applications", "create")).isFalse();
    }

    private static List<Map<?, ?>> templates() throws IOException {
        try (var input = RoleTemplatesTest.class.getResourceAsStream("/extensions/qsl-roles.yaml")) {
            assertThat(input).isNotNull();
            var roles = new java.util.ArrayList<Map<?, ?>>();
            new Yaml().loadAll(input).forEach(value -> roles.add((Map<?, ?>) value));
            return roles;
        }
    }

    @Test
    void gridMapAnonymousRoleContainsOnlyThePublicAggregateReadContract() throws IOException {
        var role = templates().stream().filter(value -> "qsl-management-public-grid-map"
            .equals(((Map<?, ?>) value.get("metadata")).get("name"))).findFirst().orElseThrow();
        var labels = (Map<?, ?>) ((Map<?, ?>) role.get("metadata")).get("labels");
        assertThat(labels.get("rbac.authorization.halo.run/aggregate-to-anonymous")).isEqualTo("true");
        assertThat((List<?>) role.get("rules")).hasSize(1);
        var rule = (Map<?, ?>) ((List<?>) role.get("rules")).getFirst();
        assertThat(rule.get("apiGroups")).isEqualTo(List.of("api.qsl.halo.run"));
        assertThat(rule.get("resources")).isEqualTo(List.of("public-grid-map"));
        assertThat(rule.get("verbs")).isEqualTo(List.of("get", "list"));
        assertThat(allows(templates().get(1), "grid-map-site-settings", "update")).isFalse();
        assertThat(allows(templates().get(1), "instances/grid-map-settings", "update")).isTrue();
    }

    @Test
    void normalRegisteredUsersReceiveOnlySelfServiceGroupWithoutConsoleOrOperatorDependency() throws IOException {
        var role = templates().stream().filter(value -> "qsl-management-self-profile"
            .equals(((Map<?, ?>) value.get("metadata")).get("name"))).findFirst().orElseThrow();
        var metadata = (Map<?, ?>) role.get("metadata");
        var labels = (Map<?, ?>) metadata.get("labels");
        var annotations = (Map<?, ?>) metadata.get("annotations");
        assertThat(labels.get("rbac.authorization.halo.run/aggregate-to-authenticated")).isEqualTo("true");
        assertThat(labels.get("rbac.authorization.halo.run/aggregate-to-anonymous")).isNull();
        assertThat(annotations.get("rbac.authorization.halo.run/dependencies")).isNull();
        // Hidden roles supply API permissions; Halo does not expose their UI permissions.
        assertThat(annotations.get("rbac.authorization.halo.run/ui-permissions")).isNull();
        for (var value : (List<?>) role.get("rules")) {
            var rule = (Map<?, ?>) value;
            assertThat(rule.get("apiGroups")).isEqualTo(List.of("uc.api.qsl.halo.run"));
            assertThat(rule.get("nonResourceURLs")).isNull();
            assertThat(((List<?>) rule.get("verbs")).stream().map(Object::toString).toList()).doesNotContain("delete", "*");
        }
        assertThat(allows(role, "profile-claims", "create")).isTrue();
        assertThat(allows(role, "profiles/addresses", "update")).isTrue();
        assertThat(allows(role, "profile-claims/approve", "create")).isFalse();
        assertThat(allows(role, "instances", "create")).isFalse();
    }

    @Test
    void claimReviewDoesNotExpandOrdinaryOperatorPermissions() throws IOException {
        var roles = templates();
        assertThat(allows(roles.getFirst(), "profile-claims", "get")).isTrue();
        for (String operation : List.of("approve", "reject", "revoke", "retry-audit")) {
            assertThat(allows(roles.getFirst(), "profile-claims/" + operation, "create")).isTrue();
            assertThat(allows(roles.get(1), "profile-claims/" + operation, "create")).isFalse();
        }
        assertThat(allows(roles.get(1), "profile-claims", "get")).isFalse();
        assertThat(allows(roles.getFirst(), "self-profile-settings", "update")).isFalse();
        for (String verb : List.of("get", "list", "create")) {
            assertThat(allows(roles.getFirst(), "profile-invitation-revocations", verb)).isTrue();
            assertThat(allows(roles.get(1), "profile-invitation-revocations", verb)).isFalse();
        }
        assertThat(allows(roles.getFirst(), "profile-invitation-revocations/continue", "create")).isTrue();
        assertThat(allows(roles.get(1), "profile-invitation-revocations/continue", "create")).isFalse();
    }

    @Test
    void anonymousInvitationRegistrationUsesOnlyNamedPageAndExactCommandPaths() throws IOException {
        var role = templates().stream().filter(value -> "qsl-management-public-registration"
            .equals(((Map<?, ?>) value.get("metadata")).get("name"))).findFirst().orElseThrow();
        var rules = ((List<?>) role.get("rules")).stream().map(value -> (Map<?, ?>) value).toList();
        assertThat(rules).hasSize(3);
        var pageRules = rules.subList(0, 2);
        for (var rule : pageRules) {
            assertThat(rule.get("apiGroups")).isEqualTo(List.of("api.qsl.halo.run"));
            assertThat(rule.get("resources")).isEqualTo(List.of("registration-invitation"));
            assertThat(rule.get("verbs")).isEqualTo(List.of("get"));
            assertThat((List<?>) rule.get("resourceNames")).hasSize(1);
        }
        // Halo 2.27.2 returns from inside the first resourceNames iteration.
        // Exercise that observed semantics rather than assuming names are ORed.
        var allowedFirstNames = pageRules.stream()
            .map(rule -> (String) ((List<?>) rule.get("resourceNames")).getFirst()).toList();
        assertThat(allowedFirstNames).containsExactly("page", "session");
        assertThat(allowedFirstNames).doesNotContain("context", "signup", "status", "*", "");
        assertThat(rules.get(2).get("nonResourceURLs")).isEqualTo(List.of(
            "/apis/api.qsl.halo.run/v1alpha1/registration-invitation/context",
            "/apis/api.qsl.halo.run/v1alpha1/registration-invitation/signup",
            "/apis/api.qsl.halo.run/v1alpha1/registration-invitation/status"));
        assertThat(rules.get(2).get("verbs")).isEqualTo(List.of("create"));
        assertThat(allows(role, "registration-invitation", "create")).isFalse();
        assertThat(allows(role, "profile-claims", "get")).isFalse();
    }

    private static boolean allows(Map<?, ?> role, String resource, String verb) {
        return ((List<?>) role.get("rules")).stream().map(value -> (Map<?, ?>) value)
            .anyMatch(rule -> rule.get("resources") instanceof List<?> resources
                && resources.contains(resource) && ((List<?>) rule.get("verbs")).contains(verb));
    }
}
