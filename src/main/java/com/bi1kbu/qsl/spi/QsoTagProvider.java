package com.bi1kbu.qsl.spi;

import java.util.List;
import java.util.Map;
import org.pf4j.ExtensionPoint;
import reactor.core.publisher.Mono;

/** Supplies display tags for a batch of QSO records the current reader may see. */
public interface QsoTagProvider extends ExtensionPoint {
    /** Stable source identifier, normally the Halo plugin name. */
    String source();

    /** Completes without blocking and emits one map keyed by input QSO ID. Use an empty map for no tags. */
    Mono<Map<String, List<String>>> tagsFor(List<Contact> contacts);

    /** Date and start time are UTC. Unknown stored values are null. */
    record Contact(String qsoId, String callSubject, String qsoDate, String timeOn) {
    }
}
