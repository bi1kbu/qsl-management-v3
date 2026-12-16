package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.reference.EquipmentModel;
import com.bi1kbu.qsl.reference.EquipmentService;
import com.bi1kbu.qsl.reference.ProfileContactFollowUps;
import com.bi1kbu.qsl.reference.ReferenceModels;
import com.bi1kbu.qsl.reference.ReferenceService;
import com.bi1kbu.qsl.reference.SharedProfile;
import com.bi1kbu.qsl.reference.SharedProfileService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import java.util.Map;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import tools.jackson.databind.annotation.JsonDeserialize;

@Component
public class ReferenceEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final SelfProfileAccounts accounts;
    private final EquipmentService equipment;
    private final SharedProfileService profiles;
    private final ProfileContactFollowUps followUps;
    private final ReferenceService references;

    public ReferenceEndpoint(AccessControl access, EquipmentService equipment,
                             SharedProfileService profiles, ReferenceService references, ProfileContactFollowUps followUps,
                             SelfProfileAccounts accounts) {
        this.access = access;
        this.accounts = accounts;
        this.equipment = equipment;
        this.profiles = profiles;
        this.followUps = followUps;
        this.references = references;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/shared-profile-subject-suggestions", request -> accounts.current()
                .flatMap(account -> profiles.subjectSuggestions(query(request), integer(request, "limit", 8)))
                .flatMap(items -> json(HttpStatus.OK, Map.of("items", items))))
            .GET("/shared-profiles", request -> access.currentActor()
                .flatMap(actor -> profiles.list(actor, query(request), deleted(request),
                    number(request, "page", 1), number(request, "size", 20),
                    enumeration(request, "order", Sort.Direction.class, Sort.Direction.ASC)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/shared-profiles", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.ProfileInput.class)
                    .flatMap(input -> profiles.create(actor, input)))
                .flatMap(value -> json(HttpStatus.CREATED, value)))
            .GET("/shared-profiles/lookup", request -> access.currentActor()
                .flatMap(actor -> profiles.lookup(actor, request.queryParam("subject")
                    .filter(value -> !value.isBlank())
                    .orElseThrow(() -> InputText.invalid("subject 不能为空"))))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET("/shared-profiles/contact-follow-ups", request -> access.currentActor()
                .flatMap(actor -> followUps.list(actor, query(request),
                    enumeration(request, "status", ReferenceModels.ContactFollowUpStatus.class, null),
                    number(request, "page", 1), number(request, "size", 20)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/shared-profile-basic-contacts", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.BasicContactInput.class)
                    .flatMap(input -> followUps.basicContact(actor, input.subject())))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/shared-profile-complete-contacts", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.CompleteContactInput.class)
                    .flatMap(input -> followUps.completeContact(actor, input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET("/shared-profiles/{id}", request -> access.currentActor()
                .flatMap(actor -> profiles.get(actor, id(request)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .PUT("/shared-profiles/{id}", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.ProfileInput.class)
                    .flatMap(input -> profiles.edit(actor, id(request), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/shared-profiles/{id}/state", request -> access.currentActor()
                .flatMap(actor -> state(request).flatMap(input -> profiles.state(actor, id(request), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/shared-profiles/{id}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> profiles.retryAudit(actor, id(request)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/shared-profiles/{id}/candidates", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.CandidateInput.class)
                    .flatMap(input -> profiles.candidate(actor, id(request), null, input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .PUT("/shared-profiles/{id}/candidates/{candidateId}", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.CandidateInput.class)
                    .flatMap(input -> profiles.candidate(actor, id(request),
                        request.pathVariable("candidateId"), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/shared-profiles/{id}/candidates/{candidateId}/state", request -> access.currentActor()
                .flatMap(actor -> state(request).flatMap(input -> profiles.candidateState(actor,
                    id(request), request.pathVariable("candidateId"), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/shared-profiles/{id}/addresses", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.AddressInput.class)
                    .flatMap(input -> profiles.address(actor, id(request), null, input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .PUT("/shared-profiles/{id}/addresses/{addressId}", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.AddressInput.class)
                    .flatMap(input -> profiles.address(actor, id(request),
                        request.pathVariable("addressId"), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/shared-profiles/{id}/addresses/{addressId}/state", request -> access.currentActor()
                .flatMap(actor -> state(request).flatMap(input -> profiles.addressState(actor,
                    id(request), request.pathVariable("addressId"), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .PUT("/shared-profiles/{id}/default-address", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.DefaultAddress.class)
                    .flatMap(input -> profiles.defaultAddress(actor, id(request), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET("/equipment-brands", request -> access.currentActor()
                .flatMap(actor -> equipment.brands(actor, query(request),
                    number(request, "page", 1), number(request, "size", 20)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/equipment-brands", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.BrandInput.class)
                    .flatMap(input -> equipment.saveBrand(actor, input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET("/equipment-entry-options", request -> access.currentActor().flatMap(equipment::entryOptions)
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET("/equipment-models", request -> access.currentActor()
                .flatMap(actor -> equipment.list(actor, query(request), enumeration(request,
                    "category", EquipmentModel.Category.class, null), deleted(request),
                    number(request, "page", 1), number(request, "size", 20), request.queryParam("brand").orElse(null)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/equipment-models", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.ModelInput.class)
                    .flatMap(input -> equipment.create(actor, input)))
                .flatMap(value -> json(HttpStatus.CREATED, value)))
            .GET("/equipment-models/{id}", request -> access.currentActor()
                .flatMap(actor -> equipment.get(actor, id(request)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .PUT("/equipment-models/{id}", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.ModelInput.class)
                    .flatMap(input -> equipment.edit(actor, id(request), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/equipment-models/{id}/state", request -> access.currentActor()
                .flatMap(actor -> state(request).flatMap(input -> equipment.state(actor, id(request), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/equipment-models/{id}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> equipment.retryAudit(actor, id(request)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET("/equipment-proposals", request -> access.currentActor()
                .flatMap(actor -> equipment.proposals(actor, query(request), enumeration(request,
                    "status", EquipmentModel.Review.class, EquipmentModel.Review.PENDING),
                    number(request, "page", 1), number(request, "size", 20)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/equipment-proposals/{id}/adopt", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.ModelInput.class)
                    .flatMap(input -> equipment.adopt(actor, id(request), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/equipment-proposals/{id}/link", request -> access.currentActor()
                .flatMap(actor -> body(request, ReferenceModels.Link.class)
                    .flatMap(input -> equipment.link(actor, id(request), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/equipment-proposals/{id}/state", request -> access.currentActor()
                .flatMap(actor -> body(request, ProposalStateBody.class)
                    .flatMap(input -> equipment.proposalState(actor, id(request), input.input())))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/equipment-proposals/{id}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> equipment.retryProposalAudit(actor, id(request)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET("/reference-suggestions", request -> access.currentActor()
                .flatMap(actor -> references.suggest(actor, request.queryParam("call").orElse(null),
                    request.queryParam("subject").orElse(null), enumeration(request,
                        "field", SharedProfile.Field.class, null), query(request), modelsOnly(request),
                    request.queryParam("brand").orElse(null)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static String id(ServerRequest request) { return request.pathVariable("id"); }
    private static String query(ServerRequest request) { return request.queryParam("query").orElse(null); }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .onErrorMap(ServerWebInputException.class,
                error -> InputText.invalid("请求内容格式无效，请核对字段类型、枚举值和UTC日期时间"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ReferenceModels.State> state(ServerRequest request) {
        return body(request, StateBody.class).map(StateBody::input);
    }

    private static int number(ServerRequest request, String name, int fallback) {
        int value = integer(request, name, fallback);
        if (value < 1 || (name.equals("size") && value > 100)) {
            throw InputText.invalid("页码须大于0，每页条数须为1–100");
        }
        return value;
    }

    private static int integer(ServerRequest request, String name, int fallback) {
        try {
            return request.queryParam(name).map(Integer::parseInt).orElse(fallback);
        } catch (NumberFormatException error) {
            throw InputText.invalid(name + " 必须是整数");
        }
    }

    private static boolean deleted(ServerRequest request) {
        String value = request.queryParam("deleted").orElse("false");
        if (!value.equals("true") && !value.equals("false")) {
            throw InputText.invalid("deleted 必须是 true 或 false");
        }
        return Boolean.parseBoolean(value);
    }

    private static boolean modelsOnly(ServerRequest request) {
        String value = request.queryParam("scope").orElse("");
        if (!value.isEmpty() && !value.equals("models")) {
            throw InputText.invalid("scope 仅支持 models 或不填写");
        }
        return value.equals("models");
    }

    private static <E extends Enum<E>> E enumeration(ServerRequest request, String name,
                                                     Class<E> type, E fallback) {
        String value = request.queryParam(name).orElse("");
        if (value.isEmpty()) { return fallback; }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException error) {
            throw InputText.invalid(name + " 的取值无效");
        }
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }

    // 包装可空布尔以拒绝缺少状态字段，避免缺项意外变成恢复操作。
    private record StateBody(@JsonDeserialize(using = IntegerInput.class) Long version, Boolean deleted) {
        ReferenceModels.State input() {
            if (deleted == null) { throw InputText.invalid("deleted 不能为空"); }
            return new ReferenceModels.State(version, deleted);
        }
    }

    private record ProposalStateBody(@JsonDeserialize(using = IntegerInput.class) Long version, Boolean ignored) {
        ReferenceModels.ProposalState input() {
            if (ignored == null) { throw InputText.invalid("ignored 不能为空"); }
            return new ReferenceModels.ProposalState(version, ignored);
        }
    }
}
