package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.spi.QsoImportService;
import java.util.List;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** Plugin callers supply data, never an actor or an authorization decision. */
@Component
public class QsoImportServiceProvider implements QsoImportService {
    private final AccessControl access;
    private final CallsignService callsigns;
    private final ActivityService activities;
    private final ImportService imports;

    public QsoImportServiceProvider(AccessControl access, CallsignService callsigns,
                                    ActivityService activities, ImportService imports) {
        this.access = access;
        this.callsigns = callsigns;
        this.activities = activities;
        this.imports = imports;
    }

    @Override
    public Mono<List<Target>> listImportTargets() {
        return access.currentActor().flatMap(callsigns::list).map(result -> result.items().stream()
            .filter(instance -> !instance.blocked() && instance.permissions().p02Operate())
            .map(instance -> new Target(instance.callsignId(), instance.callsign())).toList());
    }

    @Override
    public Mono<Activities> listActivities(String callsignId, String query, int page, int size) {
        return access.currentActor().flatMap(actor -> {
            String id = InputText.required(callsignId, "呼号实例", 100);
            return callsigns.requireOperation(actor, id, PermissionNode.P02)
                .then(Mono.defer(() -> activities.list(actor, id, query, false, page, size)))
                .map(result -> new Activities(result.items().stream()
                    .map(value -> new ActivityChoice(value.id(), value.name())).toList(),
                    result.page(), result.size(), result.total()));
        });
    }

    @Override
    public Mono<Result> submitConfirmed(Submission input) {
        return access.currentActor().flatMap(actor -> imports.submitStructured(actor, input));
    }
}
