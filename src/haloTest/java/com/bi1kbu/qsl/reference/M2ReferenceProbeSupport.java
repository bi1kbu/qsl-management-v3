package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.QsoReferences;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Fresh collaborators exercise the same real store; they do not simulate a Halo restart. */
final class M2ReferenceProbeSupport {
    private M2ReferenceProbeSupport() { }

    static Harness harness(ReactiveExtensionClient client, AccessControl access, CallsignService callsigns) {
        var operations = new ReferenceOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var writer = new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()));
        var audit = new ReferenceAudit(client, operations, writer);
        var claims = new com.bi1kbu.qsl.reference.ProfileClaimLifecycle(client, operations, writer,
            new com.bi1kbu.qsl.invitation.InvitationRevocation(client, operations, writer), access);
        var models = new EquipmentService(client, operations, audit, access);
        var profiles = new SharedProfileService(client, operations, audit, access, models, claims);
        var references = new ReferenceService(operations, models, profiles, audit);
        var qsoOperations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        qsoOperations.indexesReady();
        var qsos = new QsoService(client, callsigns, new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), qsoOperations,
            new QsoReferences(references),
            com.bi1kbu.qsl.qso.QsoProbeSupport.createActivities(client, callsigns));
        return new Harness(models, profiles, references, qsos);
    }

    static ReactiveExtensionClient failing(ReactiveExtensionClient client, Injection injection) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                try {
                    Object result = method.invoke(client, args);
                    if (!(method.getName().equals("create") || method.getName().equals("update"))
                        || !injection.selected().test(args[0]) || injection.fired().get()) {
                        return result;
                    }
                    var failure = Mono.error(new IllegalStateException("M203 controlled write failure"));
                    if (injection.afterCommit()) {
                        // An audit CAS retry is not a commit. Arm until the real write succeeds.
                        return ((Mono<?>) result).flatMap(saved -> injection.fired().compareAndSet(false, true)
                            ? failure : Mono.just(saved));
                    }
                    return injection.fired().compareAndSet(false, true) ? failure : result;
                } catch (InvocationTargetException error) { throw error.getCause(); }
            });
    }

    record Harness(EquipmentService models, SharedProfileService profiles,
                   ReferenceService references, QsoService qsos) { }
    record Injection(Predicate<Object> selected, boolean afterCommit, AtomicBoolean fired) {
        Injection(Predicate<Object> selected, boolean afterCommit) {
            this(selected, afterCommit, new AtomicBoolean());
        }
    }
}
