package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.spi.QsoTagProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

/** Adds display-only tags after the QSO read has checked access. */
@Component
public class QsoRecordTags {
    private static final Logger log = LoggerFactory.getLogger(QsoRecordTags.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final String EXTENSION_SOURCE = "通联标签扩展";

    private final ActivityService activities;
    private final ExtensionGetter extensions;

    public QsoRecordTags(ActivityService activities, ExtensionGetter extensions) {
        this.activities = activities;
        this.extensions = extensions;
    }

    public Mono<ApiModels.Qsos> forPage(ApiModels.Qsos page) {
        return dynamicTags(page.items()).map(tags -> new ApiModels.Qsos(page.items(), page.page(), page.size(),
            page.total(), page.activityTags(), tags.byId(), tags.unavailableSources()));
    }

    public Mono<ApiModels.QsoRecord> forRecord(ApiModels.QsoView qso) {
        String activityId = qso.activityId();
        Set<String> activityIds = activityId == null ? Set.of() : Set.of(activityId);
        return Mono.zip(activities.tagsForActivities(qso.callsignId(), activityIds), dynamicTags(List.of(qso)))
            .map(result -> new ApiModels.QsoRecord(qso,
                activityId == null ? List.of() : result.getT1().getOrDefault(activityId, List.of()),
                result.getT2().byId().getOrDefault(qso.qsoId(), List.of()), result.getT2().unavailableSources()));
    }

    private Mono<DynamicTags> dynamicTags(List<ApiModels.QsoView> qsos) {
        if (qsos.isEmpty()) {
            return Mono.just(new DynamicTags(Map.of(), List.of()));
        }
        var contacts = qsos.stream().map(qso -> new QsoTagProvider.Contact(qso.qsoId(),
            qso.callSubject(), qso.qsoDate(), qso.timeOn())).toList();
        var ids = contacts.stream().map(QsoTagProvider.Contact::qsoId).collect(Collectors.toUnmodifiableSet());
        return Mono.defer(() -> extensions.getEnabledExtensions(QsoTagProvider.class).collectList())
            .timeout(TIMEOUT)
            .flatMapIterable(providers -> providers)
            .flatMapSequential(provider -> read(provider, contacts, ids))
            .onErrorResume(error -> unavailable(EXTENSION_SOURCE, error))
            .collectList().map(QsoRecordTags::combine);
    }

    private Mono<Contribution> read(QsoTagProvider provider, List<QsoTagProvider.Contact> contacts, Set<String> ids) {
        return Mono.fromSupplier(() -> requiredText(provider.source()))
            .flatMap(source -> Mono.defer(() -> provider.tagsFor(contacts))
                .timeout(TIMEOUT)
                .switchIfEmpty(Mono.error(new IllegalStateException("Tag provider did not return a map")))
                .map(tags -> new Contribution(source, validate(tags, ids), false))
                .onErrorResume(error -> unavailable(source, error)))
            .onErrorResume(error -> unavailable(EXTENSION_SOURCE, error));
    }

    private static Map<String, List<String>> validate(Map<String, List<String>> tags, Set<String> ids) {
        var validated = new LinkedHashMap<String, List<String>>();
        tags.forEach((id, labels) -> {
            if (!ids.contains(id)) {
                throw new IllegalArgumentException("Tag provider returned an ID outside the batch");
            }
            validated.put(id, labels.stream().map(QsoRecordTags::requiredText).distinct().toList());
        });
        return validated;
    }

    private static String requiredText(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Tag source and label must have text");
        }
        return value.strip();
    }

    private static Mono<Contribution> unavailable(String source, Throwable error) {
        log.warn("QSO tag source {} unavailable ({})", source, error.getClass().getSimpleName());
        return Mono.just(new Contribution(source, Map.of(), true));
    }

    private static DynamicTags combine(List<Contribution> results) {
        var tags = new LinkedHashMap<String, List<ApiModels.QsoTag>>();
        for (var result : results) {
            result.byId().forEach((id, labels) -> {
                if (!labels.isEmpty()) {
                    var rowTags = tags.computeIfAbsent(id, key -> new ArrayList<>());
                    labels.forEach(label -> rowTags.add(new ApiModels.QsoTag(result.source(), label)));
                }
            });
        }
        return new DynamicTags(tags, results.stream().filter(Contribution::unavailable)
            .map(Contribution::source).distinct().toList());
    }

    private record Contribution(String source, Map<String, List<String>> byId, boolean unavailable) {
    }

    private record DynamicTags(Map<String, List<ApiModels.QsoTag>> byId, List<String> unavailableSources) {
    }
}
