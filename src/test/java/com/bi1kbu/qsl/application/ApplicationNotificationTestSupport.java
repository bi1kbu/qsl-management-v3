package com.bi1kbu.qsl.application;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.function.Function;
import reactor.core.publisher.Mono;

/** Existing business tests keep notification transport outside their subject; lifecycle tests use the real service. */
final class ApplicationNotificationTestSupport {
    private ApplicationNotificationTestSupport() { }

    static ApplicationNotificationService notifications() {
        var service = mock(ApplicationNotificationService.class);
        when(service.complete(any())).thenAnswer(call -> {
            Function<ApplicationNotificationService.Attempt, Mono<CardApplication>> business = call.getArgument(0);
            return Mono.defer(() -> business.apply(new ApplicationNotificationService.Attempt()));
        });
        when(service.ready(any(), any(), any())).thenAnswer(call -> Mono.just(call.<CardApplication>getArgument(0)));
        return service;
    }
}
