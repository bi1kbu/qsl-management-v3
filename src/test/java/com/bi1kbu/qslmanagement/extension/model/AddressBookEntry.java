package com.bi1kbu.qslmanagement.extension.model;

import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** Historical binary identity loaded through a real PF4J loader in upgrade tests. */
@GVK(group = "qsl-management.bi1kbu.com", version = "v1alpha1", kind = "AddressBookEntry",
    plural = "address-book-entries", singular = "address-book-entry")
public final class AddressBookEntry extends AbstractExtension { }
