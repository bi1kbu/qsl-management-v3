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
    void teamMailPreviewUsesOnlyItsExactNativeNonResourceCreateRule() throws IOException {
        String preview = "/apis/console.api.qsl.halo.run/v1alpha1/team-mail/preview";
        var roles = templates();
        // Halo RequestInfoFactory classifies POST /resource/name without a subresource as
        // non-resource. A resource=create rule cannot authorize this preview command.
        var rules = ((List<?>) roles.getFirst().get("rules")).stream().map(value -> (Map<?, ?>) value)
            .filter(rule -> rule.get("nonResourceURLs") instanceof List<?>).toList();
        assertThat(rules).singleElement().satisfies(rule -> {
            assertThat(rule.get("nonResourceURLs")).isEqualTo(List.of(preview));
            assertThat(rule.get("verbs")).isEqualTo(List.of("create"));
            assertThat(rule.get("resources")).isNull();
            assertThat(rule.get("apiGroups")).isNull();
        });
        assertThat(allows(roles.getFirst(), "team-mail", "create")).isFalse();
        for (int index = 1; index < roles.size(); index++) {
            var paths = ((List<?>) roles.get(index).get("rules")).stream().map(value -> (Map<?, ?>) value)
                .filter(rule -> rule.get("nonResourceURLs") instanceof List<?>)
                .flatMap(rule -> ((List<?>) rule.get("nonResourceURLs")).stream()).map(Object::toString).toList();
            assertThat(paths).doesNotContain(preview);
            assertThat(paths).noneMatch(path -> path.contains("*"));
        }
    }

    @Test
    void teamMailIsLimitedToCallsignAdministratorsAndExposesNoDeleteOrResendAction() throws IOException {
        var roles = templates();
        var administrator = roles.get(0);
        for (String resource : List.of("team-mail", "team-mail-templates", "team-mail-messages", "team-mail-requests")) {
            assertThat(allows(administrator, resource, "get")).as(resource).isTrue();
            assertThat(allows(administrator, resource, "delete")).as(resource).isFalse();
            for (int index = 1; index < roles.size(); index++) {
                for (String verb : List.of("get", "list", "create", "update", "delete")) {
                    assertThat(allows(roles.get(index), resource, verb)).as(resource + "/" + verb).isFalse();
                }
            }
        }
        assertThat(allows(administrator, "team-mail-messages", "create")).isTrue();
        assertThat(allows(administrator, "team-mail-templates", "update")).isTrue();
        assertThat(allows(administrator, "team-mail-messages", "update")).isFalse();
        assertThat(allows(administrator, "team-mail-messages/retry-audit", "create")).isTrue();
        assertThat(allows(administrator, "team-mail-messages/resend", "create")).isFalse();
    }

    @Test
    void callsignAdminInheritsOperatorUsingNativeDependency() throws IOException {
        var roles = templates();
        var admin = roles.get(0);
        var metadata = (Map<?, ?>) admin.get("metadata");
        var annotations = (Map<?, ?>) metadata.get("annotations");
        assertThat(metadata.get("name")).isEqualTo(AccessControl.CALLSIGN_ADMIN_ROLE);
        assertThat(annotations.get("rbac.authorization.halo.run/dependencies"))
            .isEqualTo("[\"qsl-management-operator\",\"qsl-management-print-read\"]");
        assertThat(annotations.get("rbac.authorization.halo.run/ui-permissions"))
            .isEqualTo("[\"plugin:qsl-management-v3:use\", \"plugin:qsl-management-v3:claim-review\", \"plugin:qsl-management-v3:mail-send\"]");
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
    void printRoleKeepsBusinessReadsSeparateFromConfigurationMaintenance() throws IOException {
        var roles = templates();
        var printer = roles.stream().filter(role -> AccessControl.PRINT_ROLE.equals(
            ((Map<?, ?>) role.get("metadata")).get("name"))).findFirst().orElseThrow();
        var metadata = (Map<?, ?>) printer.get("metadata");
        assertThat(metadata.get("labels")).isEqualTo(Map.of("halo.run/role-template", "true"));
        var annotations = (Map<?, ?>) metadata.get("annotations");
        assertThat(annotations.get("rbac.authorization.halo.run/display-name")).isEqualTo("打印工具");
        assertThat(annotations.get("rbac.authorization.halo.run/dependencies")).isNull();
        assertThat(annotations.get("rbac.authorization.halo.run/ui-permissions"))
            .isEqualTo("[\"plugin:qsl-management-v3:print\"]");
        var resources = List.of("print-info", "print-instances", "print-instances/sender",
            "print-instances/designs", "print-instances/cards", "print-instances/card-contents",
            "print-instances/parcels", "print-instances/envelopes", "print-addresses", "print-bureaus");
        assertThat(printer.get("rules")).isEqualTo(List.of(Map.of(
            "apiGroups", List.of("console.api.qsl.halo.run"),
            "resources", resources, "verbs", List.of("get", "list")), Map.of(
            "apiGroups", List.of("console.api.qsl.halo.run"),
            "resources", List.of("print-instances/templates", "print-instances/printer-profiles", "print-instances/template-bindings"),
            "verbs", List.of("get", "list", "create", "update")), Map.of(
            "apiGroups", List.of("console.api.qsl.halo.run"),
            "resources", List.of("print-instances/templates/delete", "print-instances/templates/retry-audit",
                "print-instances/printer-profiles/delete", "print-instances/printer-profiles/retry-audit",
                "print-instances/template-bindings/delete",
                "print-instances/template-bindings/retry-audit"),
            "verbs", List.of("create"))));
        for (var role : roles) {
            if (role == printer) { continue; }
            for (String resource : resources) {
                assertThat(allows(role, resource, "list") || allows(role, resource, "get")).isFalse();
            }
        }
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
        assertThat(allows(operator, "instances/record-exports", "get")).isTrue();
        assertThat(allows(operator, "instances/record-exports", "create")).isFalse();
        assertThat(allows(templates().get(2), "instances/record-exports", "get")).isFalse();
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
    void preissuedCardsHaveOnlyControlledOperatorEntries() throws IOException {
        var roles = templates();
        var operator = roles.get(1);
        for (String resource : List.of("instances/preissued-cards", "instances/preissued-cards/issue",
            "instances/preissued-cards/inspect-batch")) {
            assertThat(allows(operator, resource, "create")).as(resource).isTrue();
            assertThat(allows(operator, resource, "delete")).as(resource).isFalse();
            for (int index = 2; index < roles.size(); index++) {
                assertThat(allows(roles.get(index), resource, "create")).as(resource).isFalse();
            }
        }
        assertThat(allows(operator, "instances/preissued-cards", "get")).isTrue();
        assertThat(allows(operator, "instances/preissued-cards/activity-match", "get")).isTrue();
    }

    @Test
    void cardFlowReportHasOnlyControlledReadEntry() throws IOException {
        var roles = templates();
        assertThat(allows(roles.get(1), "instances/card-flow-report", "get")).isTrue();
        for (var verb : List.of("create", "update", "delete")) {
            assertThat(allows(roles.get(1), "instances/card-flow-report", verb)).isFalse();
        }
        for (int index = 2; index < roles.size(); index++) {
            assertThat(allows(roles.get(index), "instances/card-flow-report", "get")).isFalse();
        }
    }

    @Test
    void paperMailUsesControlledInstanceRoutesWithoutAnonymousOrSiteSettingsGrants() throws IOException {
        var roles = templates();
        var operator = roles.get(1);
        assertThat(allows(operator, "instances/paper-mail", "get")).isTrue();
        // /settings, /test and /batch-send occupy Halo's resource-name position.
        assertThat(allows(operator, "instances/paper-mail", "update")).isTrue();
        assertThat(allows(operator, "instances/paper-mail", "create")).isTrue();
        assertThat(allows(roles.get(2), "instances/paper-mail", "get")).isFalse();
        assertThat(allows(roles.get(2), "instances/paper-mail", "create")).isFalse();
        for (var resource : List.of("instances/paper-mail/send", "instances/paper-mail/skip",
            "instances/paper-mail/retry-audit")) {
            assertThat(allows(operator, resource, "create")).as(resource).isTrue();
            assertThat(allows(roles.get(2), resource, "create")).as(resource).isFalse();
        }
        for (var role : roles) {
            assertThat(allows(role, "paper-mail", "get")).isFalse();
            assertThat(allows(role, "paper-mail", "update")).isFalse();
        }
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
        var publicPosts = ((List<?>) receipt.get("rules")).stream().map(value -> (Map<?, ?>) value)
            .filter(rule -> rule.get("nonResourceURLs") instanceof List<?>).toList();
        assertThat(publicPosts).singleElement().satisfies(rule -> {
            assertThat(rule.get("verbs")).isEqualTo(List.of("create"));
            assertThat(rule.get("nonResourceURLs")).isEqualTo(List.of(
                "/apis/api.qsl.halo.run/v1alpha1/receipt/view",
                "/apis/api.qsl.halo.run/v1alpha1/receipt/confirm",
                "/apis/api.qsl.halo.run/v1alpha1/receipt/entry",
                "/apis/api.qsl.halo.run/v1alpha1/receipt/lookup",
                "/apis/api.qsl.halo.run/v1alpha1/receipt/confirm-by-number"));
        });
        for (var role : roles) {
            for (var value : (List<?>) role.get("rules")) {
                var rule = (Map<?, ?>) value;
                assertThat(rule.get("apiGroups")).isNotEqualTo(List.of("qsl-management-v3.bi1kbu.com"));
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
