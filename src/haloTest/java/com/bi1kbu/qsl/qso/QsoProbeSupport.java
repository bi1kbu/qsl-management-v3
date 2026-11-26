package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.reference.EquipmentService;
import com.bi1kbu.qsl.reference.ReferenceAudit;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.reference.ReferenceService;
import com.bi1kbu.qsl.reference.SharedProfileService;
import com.bi1kbu.qsl.security.AccessControl;
import run.halo.app.extension.ReactiveExtensionClient;

/** Real shared-data collaborators for the explicitly packaged legacy platform probes. */
public final class QsoProbeSupport {
    private QsoProbeSupport() { }

    public static QsoOperations readyOperations() {
        var operations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return operations;
    }

    public static com.bi1kbu.qsl.callsign.ActivityService createActivities(
        ReactiveExtensionClient client, com.bi1kbu.qsl.callsign.CallsignService callsigns) {
        var operations = new com.bi1kbu.qsl.callsign.CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new com.bi1kbu.qsl.callsign.ActivityService(client, callsigns, operations, new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())));
    }

    public static QsoReferences createReferences(ReactiveExtensionClient client, AccessControl access) {
        var operations = new ReferenceOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var writer = new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()));
        var audit = new ReferenceAudit(client, operations, writer);
        var claims = new com.bi1kbu.qsl.reference.ProfileClaimLifecycle(client, operations, writer,
            new com.bi1kbu.qsl.invitation.InvitationRevocation(client, operations, writer), access);
        var equipment = new EquipmentService(client, operations, audit, access);
        var profiles = new SharedProfileService(client, operations, audit, access, equipment, claims);
        return new QsoReferences(new ReferenceService(operations, equipment, profiles, audit));
    }
}
