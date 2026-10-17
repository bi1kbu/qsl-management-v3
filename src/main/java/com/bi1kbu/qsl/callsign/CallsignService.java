package com.bi1kbu.qsl.callsign;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class CallsignService {
    private final ReactiveExtensionClient client;

    public CallsignService(ReactiveExtensionClient client) {
        this.client = client;
    }

    public Mono<ApiModels.Instances> list(Actor actor) {
        var query = ListOptions.builder().andQuery(equal("spec.ready", "true"));
        if (!actor.superuser()) {
            query.andQuery(equal("spec.ownerUsername", actor.username()))
                .andQuery(equal("spec.blocked", "false"));
        }
        return client.listAll(CallsignInstance.class, query.build(),
                Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
                    Sort.Order.asc("metadata.name")))
            .concatMap(this::view)
            .collectList()
            .map(items -> new ApiModels.Instances(items, true));
    }

    public Mono<ApiModels.Instance> create(Actor actor, ApiModels.CreateInstance input) {
        String callsign = InputText.required(input.callsign(), "呼号", 64);
        String id = RequestIdentity.name("instance", actor.username(), input.requestId());
        return client.fetch(CallsignInstance.class, id)
            .switchIfEmpty(Mono.defer(() -> {
                Instant now = Instant.now();
                var instance = new CallsignInstance();
                instance.setMetadata(RequestIdentity.metadata(id));
                instance.setSpec(new CallsignInstance.Spec(callsign, actor.username(),
                    "default-" + id, false, false, actor.username(), now, actor.username(), now));
                // A failed acknowledgement can still mean the object was persisted. Re-read once;
                // only an existing object with this request's identity can complete the request.
                return client.create(instance).onErrorResume(error ->
                    client.fetch(CallsignInstance.class, id).switchIfEmpty(Mono.error(error)));
            }))
            .flatMap(instance -> {
                var spec = instance.getSpec();
                if (!spec.callsign().equals(callsign) || !spec.ownerUsername().equals(actor.username())) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                        "此请求编号已用于其他实例创建内容，请重新发起"));
                }
                if (spec.blocked() && !actor.superuser()) {
                    return Mono.error(forbidden());
                }
                return completeDefaultActivity(instance);
            })
            .flatMap(this::view);
    }

    public Mono<CallsignInstance> requireAccessible(Actor actor, String callsignId) {
        return client.fetch(CallsignInstance.class, callsignId)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "呼号实例不存在")))
            .flatMap(instance -> {
                var spec = instance.getSpec();
                if (!actor.superuser()
                    && (spec.blocked() || !spec.ownerUsername().equals(actor.username()))) {
                    return Mono.error(forbidden());
                }
                if (!spec.ready()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                        "呼号实例尚未完成创建，请重试原创建请求"));
                }
                return Mono.just(instance);
            });
    }

    public Mono<ApiModels.Instance> get(Actor actor, String callsignId) {
        return requireAccessible(actor, callsignId).flatMap(this::view);
    }

    private Mono<CallsignInstance> completeDefaultActivity(CallsignInstance instance) {
        var spec = instance.getSpec();
        return client.fetch(Activity.class, spec.defaultActivityId())
            .switchIfEmpty(Mono.defer(() -> {
                var activity = new Activity();
                activity.setMetadata(RequestIdentity.metadata(spec.defaultActivityId()));
                activity.setSpec(new Activity.Spec(instance.getMetadata().getName(), "默认活动",
                    true, spec.createdBy(), spec.createdAt(), spec.createdBy(), spec.createdAt()));
                return client.create(activity).onErrorResume(error ->
                    client.fetch(Activity.class, spec.defaultActivityId())
                        .switchIfEmpty(Mono.error(error)));
            }))
            .flatMap(activity -> {
                verifyDefaultActivity(instance, activity);
                if (spec.ready()) {
                    return Mono.just(instance);
                }
                instance.setSpec(spec.completed());
                return client.update(instance).onErrorResume(error ->
                    client.fetch(CallsignInstance.class, instance.getMetadata().getName())
                        .filter(current -> current.getSpec().equals(spec.completed()))
                        .switchIfEmpty(Mono.error(error)));
            });
    }

    private Mono<ApiModels.Instance> view(CallsignInstance instance) {
        var spec = instance.getSpec();
        return client.fetch(Activity.class, spec.defaultActivityId())
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                "默认活动缺失，需要核对实例数据")))
            .map(activity -> {
                verifyDefaultActivity(instance, activity);
                return new ApiModels.Instance(instance.getMetadata().getName(), spec.callsign(),
                    spec.ownerUsername(), spec.createdAt(),
                    new ApiModels.DefaultActivity(activity.getMetadata().getName(),
                        activity.getSpec().name()), true);
            });
    }

    private static void verifyDefaultActivity(CallsignInstance instance, Activity activity) {
        if (!activity.getSpec().defaultActivity()
            || !activity.getSpec().callsignId().equals(instance.getMetadata().getName())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "默认活动关联不一致，需要核对实例数据");
        }
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问此呼号实例或实例已被封锁");
    }
}
