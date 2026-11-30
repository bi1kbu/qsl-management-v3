package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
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
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

/** Projects current activity and extension tags and applies them to authorized log queries. */
@Component
public class QsoRecordTags {
    private static final Logger log = LoggerFactory.getLogger(QsoRecordTags.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final String EXTENSION_SOURCE = "通联标签扩展";

    private final ActivityService activities;
    private final ExtensionGetter extensions;
    private final QsoService qsos;
    private final ReactiveExtensionClient client;

    public QsoRecordTags(ActivityService activities, ExtensionGetter extensions, QsoService qsos,
                         ReactiveExtensionClient client) {
        this.activities = activities;
        this.extensions = extensions;
        this.qsos = qsos;
        this.client = client;
    }

    public Mono<ApiModels.Qsos> list(Actor actor, String callsignId, QsoQuery query, boolean deleted) {
        if (query.tag() == null) {
            return (deleted ? qsos.deleted(actor, callsignId, query) : qsos.records(actor, callsignId, query))
                .flatMap(this::forPage);
        }
        return qsos.readRecords(actor, callsignId, deleted, () -> matching(callsignId, query, deleted)
            .collect(() -> new TagPage(query), TagPage::add)
            .map(TagPage::view));
    }

    /** The caller must hold the QSO read gate and have authorized the instance and deletion state. */
    Flux<Match> matching(String callsignId, QsoQuery query, boolean deleted) {
        return Mono.zip(activities.tagsForInstance(callsignId),
                enabledProviders().onErrorMap(QsoRecordTags::filterUnavailable))
            .flatMapMany(input -> {
                var activityTags = input.getT1();
                var providers = input.getT2();
                if (providers.isEmpty()) {
                    var ids = activityTags.entrySet().stream().filter(entry -> entry.getValue().contains(query.tag()))
                        .map(Map.Entry::getKey).collect(Collectors.toSet());
                    if (ids.isEmpty()) { return Flux.empty(); }
                    return client.listAll(Qso.class, query.options(callsignId, deleted, Set.of(), ids), query.order())
                        .map(qso -> new Match(qso, activityTags.get(qso.getSpec().activityId()), List.of()));
                }
                return client.listAll(Qso.class, query.options(callsignId, deleted), query.order())
                    .buffer(100)
                    .concatMap(batch -> dynamicTags(batch.stream().map(QsoRecordTags::contact).toList(), providers)
                        .flatMapMany(result -> matches(batch, activityTags, result, query.tag())));
            });
    }

    private static Flux<Match> matches(List<Qso> qsos, Map<String, List<String>> activityTags, DynamicTags result,
                                        String label) {
        if (!result.unavailableSources().isEmpty()) { return Flux.error(filterUnavailable(null)); }
        return Flux.fromIterable(qsos).map(qso -> {
            var activityId = qso.getSpec().activityId();
            var own = activityId == null ? List.<String>of() : activityTags.getOrDefault(activityId, List.of());
            var external = result.byId().getOrDefault(qso.getMetadata().getName(), List.of());
            return new Match(qso, own, external);
        }).filter(row -> row.activityTags().contains(label)
            || row.dynamicTags().stream().anyMatch(tag -> tag.label().equals(label)));
    }

    private static QsoTagProvider.Contact contact(Qso qso) {
        var fields = qso.getSpec().fields();
        return new QsoTagProvider.Contact(qso.getMetadata().getName(), fields.callSubject(),
            fields.qsoDate() == null ? null : fields.qsoDate().toString(), fields.timeOn());
    }

    private static ResponseStatusException filterUnavailable(Throwable cause) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "动态标签暂不可用，无法完成标签筛选，请稍后重试", cause);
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
        return enabledProviders().flatMap(providers -> dynamicTags(contacts, providers))
            .onErrorResume(error -> unavailable(EXTENSION_SOURCE, error).map(item -> combine(List.of(item))));
    }

    private Mono<List<QsoTagProvider>> enabledProviders() {
        return Mono.defer(() -> extensions.getEnabledExtensions(QsoTagProvider.class).collectList()).timeout(TIMEOUT);
    }

    private Mono<DynamicTags> dynamicTags(List<QsoTagProvider.Contact> contacts, List<QsoTagProvider> providers) {
        var ids = contacts.stream().map(QsoTagProvider.Contact::qsoId).collect(Collectors.toUnmodifiableSet());
        return Flux.fromIterable(providers)
            .flatMapSequential(provider -> read(provider, contacts, ids))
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

    record Match(Qso qso, List<String> activityTags, List<ApiModels.QsoTag> dynamicTags) { }

    private static final class TagPage {
        private final QsoQuery query;
        private final long offset;
        private final List<ApiModels.QsoView> items = new ArrayList<>();
        private final Map<String, List<String>> activityTags = new LinkedHashMap<>();
        private final Map<String, List<ApiModels.QsoTag>> dynamicTags = new LinkedHashMap<>();
        private long total;

        private TagPage(QsoQuery query) {
            this.query = query;
            this.offset = (query.page() - 1L) * query.size();
        }

        private void add(Match match) {
            if (total++ < offset || items.size() >= query.size()) { return; }
            var view = ApiModels.QsoView.from(match.qso());
            items.add(view);
            if (!match.activityTags().isEmpty()) { activityTags.put(view.activityId(), match.activityTags()); }
            if (!match.dynamicTags().isEmpty()) { dynamicTags.put(view.qsoId(), match.dynamicTags()); }
        }

        private ApiModels.Qsos view() {
            return new ApiModels.Qsos(items, query.page(), query.size(), total, activityTags, dynamicTags, List.of());
        }
    }
}
