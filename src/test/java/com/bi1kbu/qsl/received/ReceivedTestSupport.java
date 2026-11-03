package com.bi1kbu.qsl.received;

/** Initialized independent gate for existing tests whose fixtures have no received items. */
public final class ReceivedTestSupport {
    private ReceivedTestSupport() { }

    public static ReceivedOperations readyOperations() {
        var operations = new ReceivedOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return operations;
    }
}
