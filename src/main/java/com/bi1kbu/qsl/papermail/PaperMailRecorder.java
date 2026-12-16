package com.bi1kbu.qsl.papermail;

import com.bi1kbu.qsl.security.AccessControl.Actor;
import reactor.core.publisher.Mono;

/** Records the immutable business event; implementations must not repeat an attempted send. */
@FunctionalInterface
public interface PaperMailRecorder {
    Mono<Void> recordEvent(Actor actor, PaperMailEvent event);
}
