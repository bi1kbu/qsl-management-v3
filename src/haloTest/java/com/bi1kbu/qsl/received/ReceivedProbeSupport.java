package com.bi1kbu.qsl.received;

/** Received-item gate for the isolated legacy probes; each probe reconstructs its own services. */
public final class ReceivedProbeSupport {
    private ReceivedProbeSupport() { }

    public static ReceivedOperations readyOperations() {
        var operations = new ReceivedOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return operations;
    }
}
