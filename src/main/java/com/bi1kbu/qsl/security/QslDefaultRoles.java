package com.bi1kbu.qsl.security;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import run.halo.app.core.extension.Role;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;

@Component
public class QslDefaultRoles {
    private final ExtensionClient client;

    public QslDefaultRoles(ExtensionClient client) {
        this.client = client;
    }

    public void ensureCreated() {
        createIfMissing("qsl-management-role-operator", "QSL 操作员", AccessControl.OPERATOR_ROLE);
        createIfMissing("qsl-management-role-callsign-admin", "QSL 呼号管理员", AccessControl.CALLSIGN_ADMIN_ROLE);
    }

    private void createIfMissing(String name, String displayName, String template) {
        if (client.fetch(Role.class, name).isPresent()) {
            return;
        }
        // Keep the assignable role in Halo so its identity and bindings survive template reloads.
        var metadata = new Metadata();
        metadata.setName(name);
        metadata.setAnnotations(new LinkedHashMap<>(Map.of(
            "rbac.authorization.halo.run/display-name", displayName,
            Role.ROLE_DEPENDENCIES_ANNO, "[\"" + template + "\"]")));
        var role = new Role();
        role.setMetadata(metadata);
        role.setRules(List.of());
        try {
            client.create(role);
        } catch (RuntimeException error) {
            // A concurrent create or a lost write result is safe only if the role now exists.
            if (client.fetch(Role.class, name).isEmpty()) {
                throw error;
            }
        }
    }
}
