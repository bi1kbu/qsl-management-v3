package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.security.AccessControl;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class ApplicationRoleResourcesTest {
    private static final String CONSOLE = "console.api.qsl.halo.run";
    private static final List<String> VERBS = List.of("get", "list", "create", "update", "patch", "delete");
    private static final List<String> MANAGEMENT_RESOURCES = List.of("instances/application-settings",
        "instances/application-settings/retry-audit", "bureau-proposals", "bureau-proposals/approve-new",
        "bureau-proposals/approve-existing", "bureau-proposals/reject", "bureau-proposals/continue",
        "bureau-proposals/retry-audit");

    @Test
    void callsignAdministratorCanMaintainSettingsAndReviewBureauProposals() throws Exception {
        var admin = role(roles(), AccessControl.CALLSIGN_ADMIN_ROLE);

        for (String resource : List.of("instances/application-settings", "bureau-proposals")) {
            for (String verb : List.of("get", "list")) {
                assertThat(allows(admin, CONSOLE, resource, verb)).as(resource + " " + verb).isTrue();
            }
        }
        assertThat(allows(admin, CONSOLE, "instances/application-settings", "update")).isTrue();
        for (String resource : MANAGEMENT_RESOURCES) {
            if (!resource.equals("instances/application-settings") && !resource.equals("bureau-proposals")) {
                assertThat(allows(admin, CONSOLE, resource, "create")).as(resource).isTrue();
            }
        }
        assertThat(map(map(admin, "metadata"), "annotations").get("rbac.authorization.halo.run/dependencies"))
            .isEqualTo("[\"qsl-management-operator\",\"qsl-management-print-read\"]");
    }

    @Test
    void operatorGetsApplicationReadsAndExplicitReviewActionsWithoutRawWrites() throws Exception {
        var operator = role(roles(), AccessControl.OPERATOR_ROLE);

        assertThat(resourceGrants(operator).filter(grant -> grant.resource().startsWith("instances/application")))
            .containsExactlyInAnyOrder(new Grant(CONSOLE, "instances/applications", "get"),
                new Grant(CONSOLE, "instances/applications", "list"),
                new Grant(CONSOLE, "instances/applications/continue-submission", "create"),
                new Grant(CONSOLE, "instances/applications/request-correction", "create"),
                new Grant(CONSOLE, "instances/applications/submit-correction", "create"),
                new Grant(CONSOLE, "instances/applications/reject", "create"),
                new Grant(CONSOLE, "instances/applications/approve", "create"),
                new Grant(CONSOLE, "instances/applications/correction-link", "get"),
                new Grant(CONSOLE, "instances/applications/build", "get"),
                new Grant(CONSOLE, "instances/applications/build", "create"),
                new Grant(CONSOLE, "instances/applications/end-item", "create"));
        for (String resource : MANAGEMENT_RESOURCES) {
            for (String verb : VERBS) {
                assertThat(allows(operator, CONSOLE, resource, verb)).as(resource + " " + verb).isFalse();
            }
        }
        for (String verb : List.of("create", "update", "patch", "delete")) {
            assertThat(allows(operator, CONSOLE, "instances/applications", verb)).as(verb).isFalse();
        }
        assertThat(map(map(operator, "metadata"), "annotations").containsKey("rbac.authorization.halo.run/dependencies"))
            .isFalse();
        assertThat(rules(operator)).allSatisfy(rule -> assertThat(rule.containsKey("nonResourceURLs")).isFalse());
    }

    @Test
    void anonymousRolesPermitOnlyExplicitPublicEndpoints() throws Exception {
        var anonymous = roles().stream().filter(role -> "true".equals(map(map(role, "metadata"), "labels")
            .get("rbac.authorization.halo.run/aggregate-to-anonymous"))).toList();
        assertThat(anonymous).extracting(role -> (String) map(role, "metadata").get("name"))
            .containsExactlyInAnyOrder("qsl-management-public-receipt", "qsl-management-public-applications",
                "qsl-management-public-grid-map", "qsl-management-public-registration",
                "qsl-management-public-card-query");
        var query = role(anonymous, "qsl-management-public-card-query");
        assertThat(resourceGrants(query)).containsExactlyInAnyOrder(
            new Grant("api.qsl.halo.run", "cards", "get"),
            new Grant("api.qsl.halo.run", "legacy-page", "get"),
            new Grant("api.qsl.halo.run", "legacy-page", "list"));
        rules(query).stream().filter(rule -> strings(rule, "resources").contains("cards"))
            .forEach(rule -> assertThat(strings(rule, "resourceNames")).containsExactly("page"));
        assertThat(rules(query).stream().filter(rule -> rule.containsKey("nonResourceURLs")).toList())
            .singleElement().satisfies(rule -> {
                assertThat(strings(rule, "nonResourceURLs")).containsExactlyInAnyOrder(
                    "/apis/api.qsl.halo.run/v1alpha1/public-card-query/entry",
                    "/apis/api.qsl.halo.run/v1alpha1/public-card-query/records");
                assertThat(strings(rule, "verbs")).containsExactly("create");
            });
        var gridMap = role(anonymous, "qsl-management-public-grid-map");
        assertThat(resourceGrants(gridMap)).containsExactlyInAnyOrder(
            new Grant("api.qsl.halo.run", "public-grid-map", "get"),
            new Grant("api.qsl.halo.run", "public-grid-map", "list"));
        assertThat(rules(gridMap)).allSatisfy(rule -> assertThat(rule.containsKey("nonResourceURLs")).isFalse());
        assertThat(role(anonymous, "qsl-management-public-receipt")).satisfies(role -> {
            assertThat(map(role, "metadata").get("name")).isEqualTo("qsl-management-public-receipt");
            assertThat(resourceGrants(role)).containsExactlyInAnyOrder(
                new Grant("api.qsl.halo.run", "receipt", "list"), new Grant("api.qsl.halo.run", "receipt", "get"));
            var nonResourceRules = rules(role).stream().filter(rule -> rule.containsKey("nonResourceURLs")).toList();
            assertThat(nonResourceRules).singleElement().satisfies(rule -> {
                assertThat(strings(rule, "nonResourceURLs")).containsExactlyInAnyOrder(
                    "/apis/api.qsl.halo.run/v1alpha1/receipt/view",
                    "/apis/api.qsl.halo.run/v1alpha1/receipt/confirm",
                    "/apis/api.qsl.halo.run/v1alpha1/receipt/entry",
                    "/apis/api.qsl.halo.run/v1alpha1/receipt/lookup",
                    "/apis/api.qsl.halo.run/v1alpha1/receipt/confirm-by-number");
                assertThat(strings(rule, "verbs")).containsExactly("create");
            });
            assertThat(map(map(role, "metadata"), "annotations").containsKey("rbac.authorization.halo.run/dependencies"))
                .isFalse();
        });
        var correction = role(anonymous, "qsl-management-public-applications");
        assertThat(resourceGrants(correction)).containsExactlyInAnyOrder(
            new Grant("api.qsl.halo.run", "application-progress", "get"),
            new Grant("api.qsl.halo.run", "application-progress", "list"),
            new Grant("api.qsl.halo.run", "application-correction", "get"),
            new Grant("api.qsl.halo.run", "application-correction", "list"),
            new Grant("api.qsl.halo.run", "public-applications", "get"),
            new Grant("api.qsl.halo.run", "public-applications", "list"),
            new Grant("api.qsl.halo.run", "public-applications/send", "create"),
            new Grant("api.qsl.halo.run", "public-applications/verify", "create"));
        rules(correction).stream().filter(rule -> strings(rule, "resources").contains("public-applications/send")
            || strings(rule, "resources").contains("public-applications/verify"))
            .forEach(rule -> assertThat(strings(rule, "resourceNames")).containsExactly("email"));
        assertThat(rules(correction).stream().filter(rule -> rule.containsKey("nonResourceURLs")).toList())
            .singleElement().satisfies(rule -> {
            assertThat(strings(rule, "nonResourceURLs")).containsExactlyInAnyOrder(
                "/apis/api.qsl.halo.run/v1alpha1/application-progress/view",
                "/apis/api.qsl.halo.run/v1alpha1/application-correction/view",
                "/apis/api.qsl.halo.run/v1alpha1/application-correction/submit",
                "/apis/api.qsl.halo.run/v1alpha1/application-correction/bureaus",
                "/apis/api.qsl.halo.run/v1alpha1/public-applications/entry",
                "/apis/api.qsl.halo.run/v1alpha1/public-applications/online-callsign",
                "/apis/api.qsl.halo.run/v1alpha1/public-applications/qsos",
                "/apis/api.qsl.halo.run/v1alpha1/public-applications/designs",
                "/apis/api.qsl.halo.run/v1alpha1/public-applications/bureaus",
                "/apis/api.qsl.halo.run/v1alpha1/public-applications/submit");
            assertThat(strings(rule, "verbs")).containsExactly("create");
        });
    }

    @Test
    void roleTemplatesNeverGrantRawExtensionAccessOrWildcardApplicationRoutes() throws Exception {
        for (var role : roles()) {
            String name = String.valueOf(map(role, "metadata").get("name"));
            for (var rule : rules(role)) {
                assertThat(strings(rule, "apiGroups")).as(name).doesNotContain("qsl-management-v3.bi1kbu.com", "*");
                assertThat(strings(rule, "resources")).as(name).noneMatch(resource -> resource.contains("*"));
                assertThat(strings(rule, "nonResourceURLs")).as(name)
                    .noneMatch(path -> path.contains("/apis/qsl-management-v3.bi1kbu.com/") || path.contains("*"));
            }
        }
    }

    private static List<Map<?, ?>> roles() throws Exception {
        try (var input = ApplicationRoleResourcesTest.class.getResourceAsStream("/extensions/qsl-roles.yaml")) {
            assertThat(input).isNotNull();
            var roles = new ArrayList<Map<?, ?>>();
            new Yaml().loadAll(new InputStreamReader(input, StandardCharsets.UTF_8))
                .forEach(value -> roles.add((Map<?, ?>) value));
            return roles;
        }
    }

    private static Map<?, ?> role(List<Map<?, ?>> roles, String name) {
        return roles.stream().filter(role -> name.equals(map(role, "metadata").get("name"))).findFirst().orElseThrow();
    }

    private static List<Map<?, ?>> rules(Map<?, ?> role) {
        return ((List<?>) role.get("rules")).stream().<Map<?, ?>>map(value -> (Map<?, ?>) value).toList();
    }

    private static Map<?, ?> map(Map<?, ?> parent, String key) {
        return (Map<?, ?>) parent.get(key);
    }

    private static List<String> strings(Map<?, ?> parent, String key) {
        return parent.get(key) instanceof List<?> values ? values.stream().map(Object::toString).toList() : List.of();
    }

    private static Stream<Grant> resourceGrants(Map<?, ?> role) {
        return rules(role).stream().flatMap(rule -> strings(rule, "apiGroups").stream().flatMap(group ->
            strings(rule, "resources").stream().flatMap(resource -> strings(rule, "verbs").stream()
                .map(verb -> new Grant(group, resource, verb)))));
    }

    private static boolean allows(Map<?, ?> role, String group, String resource, String verb) {
        return resourceGrants(role).anyMatch(grant -> (grant.group().equals(group) || grant.group().equals("*"))
            && (grant.resource().equals(resource) || grant.resource().equals("*"))
            && (grant.verb().equals(verb) || grant.verb().equals("*")));
    }

    private record Grant(String group, String resource, String verb) { }
}
