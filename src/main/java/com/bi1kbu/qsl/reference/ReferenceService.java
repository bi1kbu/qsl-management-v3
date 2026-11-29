package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.ReferenceModels.Completion;
import com.bi1kbu.qsl.reference.ReferenceModels.EquipmentInput;
import com.bi1kbu.qsl.reference.ReferenceModels.Suggestion;
import com.bi1kbu.qsl.reference.ReferenceModels.Suggestions;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import org.springframework.stereotype.Component;

/** Shared-data collaboration boundary. It never reads private QSO or card storage. */
@Component
public class ReferenceService {
    private final ReferenceOperations operations;
    private final EquipmentService equipment;
    private final SharedProfileService profiles;
    private final ReferenceAudit audit;

    public ReferenceService(ReferenceOperations operations, EquipmentService equipment,
                            SharedProfileService profiles, ReferenceAudit audit) {
        this.operations = operations;
        this.equipment = equipment;
        this.profiles = profiles;
        this.audit = audit;
    }

    public Mono<ReferenceContribution> prepare(String id, String subject, String actor, Instant at,
                                               List<EquipmentInput> inputs,
                                               Map<SharedProfile.Field, String> values,
                                               List<ReferenceContribution.Equipment> previous) {
        return operations.run(() -> Flux.fromIterable(inputs)
            .filter(input -> input.value() != null)
            .concatMap(input -> {
                // A later adoption must not reclassify unchanged historical input on an edit.
                var retained = previous.stream().filter(old -> old.category() == input.category()
                    && old.counterpart() == input.counterpart()
                    && ReferenceText.key(old.value()).equals(ReferenceText.key(input.value()))).findFirst();
                if (retained.isPresent()) {
                    var old = retained.get();
                    return Mono.just(new ReferenceContribution.Equipment(old.category(), input.value(),
                        old.modelId(), old.counterpart(), old.deletedMatch()));
                }
                // An unchanged historical link can be retained, but feedlines no longer get classified.
                if (input.category() == EquipmentModel.Category.FEEDLINE) { return Mono.empty(); }
                return equipment.find(input.category(), input.value())
                    .map(model -> new ReferenceContribution.Equipment(input.category(), input.value(),
                        model.getMetadata().getName(), input.counterpart(), model.getSpec().deleted()))
                    .defaultIfEmpty(new ReferenceContribution.Equipment(input.category(), input.value(),
                        null, input.counterpart(), false));
            }).collectList().map(items -> new ReferenceContribution(id, subject, actor, at, items, values)));
    }

    public Mono<Completion> complete(ReferenceContribution contribution) {
        return operations.run(() -> {
            var warnings = new ArrayList<String>();
            var candidates = new LinkedHashMap<SharedProfile.Field, KnownValue>();
            contribution.values().forEach((field, value) -> candidates.put(field, new KnownValue(value, null)));
            var catalogItems = Flux.fromIterable(contribution.equipment())
                .filter(item -> item.category() != EquipmentModel.Category.FEEDLINE);
            return catalogItems.concatMap(item -> {
                if (item.deletedMatch()) {
                    warnings.add("型号已软删除，未补入曾用资料：" + item.value());
                    return Mono.empty();
                }
                if (item.modelId() == null) {
                    return equipment.propose(contribution, item).doOnNext(proposal -> {
                        warnings.add("本次未知型号未补入曾用资料，请到设备库核对待整理记录：" + item.value());
                    }).then();
                }
                return equipment.approved(item.modelId()).flatMap(model -> {
                    if (model.getSpec().deleted()) {
                        warnings.add("型号已软删除，未补入曾用资料：" + item.value());
                        return Mono.empty();
                    }
                    if (model.getPendingAudit() != null) {
                        return audit.finish(model).then(Mono.fromRunnable(() -> addModel(candidates, item, model)));
                    }
                    addModel(candidates, item, model);
                    return Mono.empty();
                });
            }).then(Mono.defer(() -> contribution.subject() == null
                ? Mono.just(new Completion(null, warnings.stream().distinct().toList()))
                : supplement(contribution, candidates, warnings)
                    .map(profile -> new Completion(profile.getMetadata().getName(), warnings.stream().distinct().toList()))));
        });
    }

    private static void addModel(Map<SharedProfile.Field, KnownValue> candidates,
                                 ReferenceContribution.Equipment item, EquipmentModel model) {
        if (item.counterpart()) {
            candidates.put(SharedProfile.Field.valueOf(item.category().name()),
                new KnownValue(model.getSpec().name(), model.getMetadata().getName()));
        }
    }

    private Mono<SharedProfile> supplement(ReferenceContribution contribution,
                                           Map<SharedProfile.Field, KnownValue> values,
                                           List<String> warnings) {
        var originalActor = new Actor(contribution.actor(), false, false, true);
        return profiles.bySubject(contribution.subject()).flatMap(audit::finish)
            .switchIfEmpty(Mono.defer(() -> {
                var created = profiles.newProfile(contribution.subject(),
                    ReferenceText.id("profile", "qso:" + contribution.id()), originalActor, contribution.occurredAt());
                return profiles.save(created, null, originalActor, contribution.occurredAt(),
                    "CREATE_FROM_QSO", "create");
            })).flatMap(profile -> {
                var before = profile.getSpec();
                if (before.deleted()) {
                    warnings.add("对方共享档案已软删除，未补入曾用资料；可在公共资料中人工恢复");
                    return Mono.just(profile);
                }
                var next = new ArrayList<>(before.candidates());
                values.forEach((field, value) -> {
                    var existing = next.stream().filter(item -> item.field() == field
                        && (value.modelId() != null && value.modelId().equals(item.modelId())
                        || ReferenceText.key(item.value()).equals(ReferenceText.key(value.value())))).findFirst();
                    if (existing.isPresent()) {
                        if (existing.get().deleted()) {
                            warnings.add("曾用资料已软删除，未自动恢复：" + value.value());
                        }
                        return;
                    }
                    next.add(new SharedProfile.Candidate(
                        "candidate-" + UUID.randomUUID(), field,
                        value.value(), value.modelId(), "日志录入", false, contribution.actor(),
                        contribution.occurredAt(), contribution.actor(), contribution.occurredAt()));
                });
                if (next.equals(before.candidates())) { return Mono.just(profile); }
                profile.setSpec(new SharedProfile.Spec(before.subject(), before.note(), before.email(),
                    false, next, before.addresses(), before.defaultAddressId(), before.createdBy(),
                    before.createdAt(), contribution.actor(), contribution.occurredAt(), before.phone(),
                    before.receivingMethod(), before.receivingBureauId()));
                return profiles.save(profile, before, originalActor, contribution.occurredAt(),
                    "SUPPLEMENT_FROM_QSO", contribution.id() + ":supplement:" + UUID.randomUUID());
            });
    }

    public Mono<Suggestions> suggest(Actor actor, String call, String suppliedSubject,
                                      SharedProfile.Field field, String query, boolean modelsOnly) {
        return suggest(actor, call, suppliedSubject, field, query, modelsOnly, null);
    }

    public Mono<Suggestions> suggest(Actor actor, String call, String suppliedSubject,
                                     SharedProfile.Field field, String query, boolean modelsOnly, String brand) {
        return operations.run(() -> equipment.allowed(actor).then(Mono.defer(() -> {
            String full = modelsOnly ? null : InputText.optional(call, "对方完整呼号", 64);
            String supplied = modelsOnly ? null : InputText.optional(suppliedSubject, "对方主体", 64);
            String subject = full == null ? null : supplied == null ? CallsignSubject.suggestion(full)
                : CallsignSubject.resolve(full, supplied);
            String filter = Objects.requireNonNullElse(InputText.optional(query, "查询内容", 500), "");
            boolean requiresSubject = full != null && subject == null;
            if (field == null) { return Mono.just(new Suggestions(subject, requiresSubject, List.of())); }
            String brandFilter = InputText.optional(brand, "品牌查询", 200);
            return brandFilter == null ? suggestions(subject, field, filter, modelsOnly, requiresSubject, null)
                : equipment.matchingBrands(brandFilter).flatMap(brands ->
                    suggestions(subject, field, filter, modelsOnly, requiresSubject, brands));
        })));
    }

    private Mono<Suggestions> suggestions(String subject, SharedProfile.Field field, String filter,
                                          boolean modelsOnly, boolean requiresSubject, Set<String> brands) {
        var items = new LinkedHashMap<String, Suggestion>();
        Mono<Void> used = modelsOnly || subject == null ? Mono.empty() : profiles.bySubject(subject)
            .filter(profile -> !profile.getSpec().deleted())
            .flatMapMany(profile -> Flux.fromIterable(profile.getSpec().candidates()))
            .filter(candidate -> !candidate.deleted() && candidate.field() == field)
            .concatMap(candidate -> {
                if (candidate.modelId() == null || field == SharedProfile.Field.FEEDLINE) {
                    return brands == null ? Mono.just(new KnownValue(candidate.value(), null)) : Mono.empty();
                }
                return equipment.approved(candidate.modelId()).filter(model -> !model.getSpec().deleted())
                    .filter(model -> brands == null || brands.contains(EquipmentService.brandKey(model.getSpec().brand())))
                    .flatMap(model -> equipment.label(model).map(label ->
                        new KnownValue(model.getSpec().name(), candidate.modelId(), label)));
            })
            .filter(value -> ReferenceText.key(value.label()).contains(ReferenceText.key(filter)))
            .take(20).doOnNext(value -> {
                String key = value.modelId() == null
                    ? ReferenceText.key(value.value()) : "model:" + value.modelId();
                items.put(key, new Suggestion(value.modelId() == null ? key : value.modelId(),
                    value.value(), "USED", value.label()));
            }).then();
        var category = SharedProfileService.category(field);
        Mono<Void> models = category == null ? Mono.empty() : Mono.defer(() -> equipment.suggestions(category, filter, brands)
            .flatMapMany(Flux::fromIterable)
            .filter(model -> !items.containsKey("model:" + model.getMetadata().getName()))
            .take(20 - items.size()).flatMapSequential(model -> equipment.label(model).map(label ->
                new Suggestion(model.getMetadata().getName(), model.getSpec().name(), "MODEL", label)), 8)
            .doOnNext(item -> items.put("model:" + item.id(), item)).then());
        return used.then(models).then(Mono.fromSupplier(() ->
            new Suggestions(subject, requiresSubject, List.copyOf(items.values()))));
    }

    private record KnownValue(String value, String modelId, String label) {
        KnownValue(String value, String modelId) { this(value, modelId, value); }
    }
}
