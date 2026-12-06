package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.audit.AuditService;
import com.bi1kbu.qsl.audit.AuditQuery;
import com.bi1kbu.qsl.audit.AuditViewQuery;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardQuery;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.qso.QsoRecordTags;
import com.bi1kbu.qsl.qso.QsoCommands;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class QslEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final CallsignService callsigns;
    private final QsoService qsos;
    private final QsoRecordTags qsoTags;
    private final CardService cards;
    private final StockService stock;
    private final AuditService audit;

    public QslEndpoint(AccessControl access, CallsignService callsigns, QsoService qsos,
                       CardService cards, StockService stock, AuditService audit, QsoRecordTags qsoTags) {
        this.access = access;
        this.callsigns = callsigns;
        this.qsos = qsos;
        this.qsoTags = qsoTags;
        this.cards = cards;
        this.stock = stock;
        this.audit = audit;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/audit/instances", request -> access.currentActor()
                .flatMap(actor -> actor.superuser() ? callsigns.list(actor)
                    : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "全站审计仅允许超级管理员")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/audit/view", request -> access.currentActor()
                .flatMap(actor -> audit.summaries(actor, null, auditViewQuery(request)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/audit/view", request -> access.currentActor()
                .flatMap(actor -> audit.summaries(actor, request.pathVariable("callsignId"), auditViewQuery(request)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/audit/detail", request -> access.currentActor()
                .flatMap(actor -> auditDetail(actor, request, null))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/audit/detail", request -> access.currentActor()
                .flatMap(actor -> auditDetail(actor, request, request.pathVariable("callsignId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/audit", request -> access.currentActor()
                .flatMap(actor -> auditQuery(actor, request, null))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/audit", request -> access.currentActor()
                .flatMap(actor -> auditQuery(actor, request, request.pathVariable("callsignId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/audit-pending", request -> access.currentActor()
                .flatMap(actor -> cards.pending(actor, request.pathVariable("callsignId"),
                    cardQuery(request)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/cards/{cardId}/status", request -> access.currentActor()
                .flatMap(actor -> cards.status(actor, request.pathVariable("callsignId"),
                    request.pathVariable("cardId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards/{cardId}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> cards.retryAudit(actor, request.pathVariable("callsignId"),
                    request.pathVariable("cardId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/card-instances", request -> access.currentActor().flatMap(callsigns::listCardInstances)
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET("/card-instances/{callsignId}", request -> access.currentActor()
                .flatMap(actor -> callsigns.cardContext(actor, request.pathVariable("callsignId")))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET("/instances", request -> access.currentActor().flatMap(callsigns::list)
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances", request -> access.currentActor().flatMap(actor ->
                body(request, ApiModels.CreateInstance.class)
                    .flatMap(input -> callsigns.create(actor, input)))
                .flatMap(result -> json(HttpStatus.CREATED, result)))
            .POST("/instances/{callsignId}/complete", request -> access.currentActor()
                .flatMap(actor -> callsigns.complete(actor, request.pathVariable("callsignId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}", request -> access.currentActor()
                .flatMap(actor -> callsigns.get(actor, request.pathVariable("callsignId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .PUT("/instances/{callsignId}/profile", request -> access.currentActor()
                .flatMap(actor -> body(request, ApiModels.EditProfile.class)
                    .flatMap(input -> callsigns.editProfile(actor, request.pathVariable("callsignId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> callsigns.retryAudit(actor, request.pathVariable("callsignId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/qsos/audit-pending", request -> access.currentActor()
                .flatMap(actor -> qsos.pending(actor, request.pathVariable("callsignId"),
                    number(request, "page", 1), number(request, "size", 20)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/qsos/deleted", request -> access.currentActor()
                .flatMap(actor -> qsoTags.list(actor, request.pathVariable("callsignId"), qsoQuery(request), true))
                .flatMap(QslEndpoint::qsoReadResponse))
            .GET("/instances/{callsignId}/qsos/callsign-suggestions", request -> access.currentActor()
                .flatMap(actor -> qsos.callsignSuggestions(actor, request.pathVariable("callsignId"),
                    request.queryParam("query").orElse(null)))
                .flatMap(result -> json(HttpStatus.OK, java.util.Map.of("items", result))))
            .GET("/instances/{callsignId}/qsos/{qsoId}", request -> access.currentActor()
                .flatMap(actor -> qsos.get(actor, request.pathVariable("callsignId"), request.pathVariable("qsoId")))
                .flatMap(qsoTags::forRecord)
                .flatMap(QslEndpoint::qsoReadResponse))
            .POST("/instances/{callsignId}/qsos/{qsoId}/change-activity", request -> access.currentActor()
                .flatMap(actor -> body(request, QsoCommands.ChangeActivity.class)
                    .flatMap(input -> qsos.changeActivity(actor, request.pathVariable("callsignId"),
                        request.pathVariable("qsoId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/qsos/{qsoId}/allow-card", request -> access.currentActor()
                .flatMap(actor -> body(request, QsoCommands.AllowCard.class)
                    .flatMap(input -> qsos.allowCard(actor, request.pathVariable("callsignId"),
                        request.pathVariable("qsoId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/qsos/{qsoId}/soft-delete", request -> access.currentActor()
                .flatMap(actor -> body(request, QsoCommands.Delete.class)
                    .flatMap(input -> qsos.softDelete(actor, request.pathVariable("callsignId"),
                        request.pathVariable("qsoId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .PUT("/instances/{callsignId}/qsos/{qsoId}", request -> access.currentActor()
                .flatMap(actor -> body(request, ApiModels.EditQso.class)
                    .flatMap(input -> qsos.edit(actor, request.pathVariable("callsignId"),
                        request.pathVariable("qsoId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/qsos/{qsoId}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> qsos.retryAudit(actor, request.pathVariable("callsignId"), request.pathVariable("qsoId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/qsos/{qsoId}/resume-reference", request -> access.currentActor()
                .flatMap(actor -> qsos.resumeReference(actor, request.pathVariable("callsignId"),
                    request.pathVariable("qsoId")))
                .flatMap(result -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(result))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .GET("/instances/{callsignId}/qsos", request -> access.currentActor()
                .flatMap(actor -> qsoTags.list(actor, request.pathVariable("callsignId"), qsoQuery(request), false))
                .flatMap(QslEndpoint::qsoReadResponse))
            .POST("/instances/{callsignId}/qsos", request -> access.currentActor()
                .flatMap(actor -> body(request, ApiModels.CreateQso.class)
                    .flatMap(input -> qsos.create(actor, request.pathVariable("callsignId"), input)))
                .flatMap(result -> json(HttpStatus.CREATED, result)))
            .GET("/instances/{callsignId}/stock-summary", request -> access.currentActor()
                .flatMap(actor -> stock.summaries(actor, request.pathVariable("callsignId"),
                    request.queryParams().get("cardDesignId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/carddesigns", request -> access.currentActor()
                .flatMap(actor -> body(request, StockModels.CreateDesign.class)
                    .flatMap(input -> stock.createDesign(actor, request.pathVariable("callsignId"), input)))
                .flatMap(result -> json(HttpStatus.CREATED, result)))
            .GET("/instances/{callsignId}/carddesigns", request -> access.currentActor()
                .flatMap(actor -> stock.listDesigns(actor, request.pathVariable("callsignId"),
                    number(request, "page", 1), number(request, "size", 20),
                    flag(request, "deleted"), flag(request, "selectable"), usage(request)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/carddesigns/audit-pending", request -> access.currentActor()
                .flatMap(actor -> stock.pendingDesigns(actor, request.pathVariable("callsignId"),
                    number(request, "page", 1), number(request, "size", 20)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/carddesigns/{designId}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> stock.retryDesignAudit(actor, request.pathVariable("callsignId"),
                    request.pathVariable("designId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .PUT("/instances/{callsignId}/carddesigns/{designId}", request -> access.currentActor()
                .flatMap(actor -> body(request, StockModels.UpdateDesign.class)
                    .flatMap(input -> stock.updateDesign(actor, request.pathVariable("callsignId"),
                        request.pathVariable("designId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/carddesigns/{designId}/soft-delete", request -> access.currentActor()
                .flatMap(actor -> body(request, StockModels.ChangeStock.class)
                    .flatMap(input -> stock.softDeleteDesign(actor, request.pathVariable("callsignId"),
                        request.pathVariable("designId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/carddesigns/{designId}", request -> access.currentActor()
                .flatMap(actor -> stock.getDesign(actor, request.pathVariable("callsignId"),
                    request.pathVariable("designId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/cards/deleted", request -> access.currentActor()
                .flatMap(actor -> cards.deleted(actor, request.pathVariable("callsignId"),
                    cardQuery(request)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/cards", request -> access.currentActor()
                .flatMap(actor -> cards.list(actor, request.pathVariable("callsignId"),
                    cardQuery(request)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.CreateCard.class)
                    .flatMap(input -> cards.create(actor, request.pathVariable("callsignId"), input)))
                .flatMap(result -> json(HttpStatus.CREATED, result)))
            .POST("/instances/{callsignId}/eyeball-cards", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.CreateEyeball.class)
                    .flatMap(input -> cards.createEyeball(actor, request.pathVariable("callsignId"), input)))
                .flatMap(result -> json(HttpStatus.CREATED, result)))
            .PUT("/instances/{callsignId}/cards/{cardId}/eyeball", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.EditEyeball.class)
                    .flatMap(input -> cards.editEyeball(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/cards/eyeball-summary", request -> access.currentActor()
                .flatMap(actor -> cards.eyeballSummary(actor, request.pathVariable("callsignId"),
                    request.queryParam("exchangeId").orElse(null)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards/{cardId}/handover", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.ChangeHandover.class)
                    .flatMap(input -> cards.recordHandover(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/cards/{cardId}", request -> access.currentActor()
                .flatMap(actor -> cards.get(actor, request.pathVariable("callsignId"),
                    request.pathVariable("cardId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/cards/{cardId}/note", request -> access.currentActor()
                .flatMap(actor -> cards.note(actor, request.pathVariable("callsignId"),
                    request.pathVariable("cardId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .PUT("/instances/{callsignId}/cards/{cardId}/note", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.EditNote.class)
                    .flatMap(input -> cards.editNote(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .PUT("/instances/{callsignId}/cards/{cardId}", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.EditCard.class)
                    .flatMap(input -> cards.edit(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .PUT("/instances/{callsignId}/cards/{cardId}/qsos/{qsoId}", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.EditCard.class)
                    .flatMap(input -> cards.editSnapshot(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), request.pathVariable("qsoId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards/{cardId}/postal-receipt", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.ConfirmPostalReceipt.class)
                    .flatMap(input -> cards.confirmPostalReceipt(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards/{cardId}/postal-recall", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.RecallPostalDelivery.class)
                    .flatMap(input -> cards.recallPostalDelivery(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards/{cardId}/cancel-postal-recall", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.CancelPostalRecall.class)
                    .flatMap(input -> cards.cancelPostalRecall(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards/{cardId}/complete", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.CompleteCard.class)
                    .flatMap(input -> cards.complete(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/cards/{cardId}/actions", request -> access.currentActor()
                .flatMap(actor -> cards.actions(actor, request.pathVariable("callsignId"),
                    request.pathVariable("cardId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards/{cardId}/void", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.VoidCard.class)
                    .flatMap(input -> cards.voidCard(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards/{cardId}/release", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.ChangeCard.class)
                    .flatMap(input -> cards.release(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/cards/{cardId}/soft-delete", request -> access.currentActor()
                .flatMap(actor -> body(request, CardModels.ChangeCard.class)
                    .flatMap(input -> cards.softDelete(actor, request.pathVariable("callsignId"),
                        request.pathVariable("cardId"), input)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error ->
                    ServerResponse.status(error.getStatusCode())
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new ApiModels.Error(error.getStatusCode().value(),
                            error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private Mono<?> auditDetail(Actor actor, ServerRequest request, String callsignId) {
        return audit.detail(actor, callsignId, request.queryParam("shardName").orElse(null),
            number(request, "entryIndex", -1), request.queryParam("eventId").orElse(null));
    }

    private Mono<?> auditQuery(Actor actor, ServerRequest request, String callsignId) {
        String date = request.queryParam("date").orElse(null);
        int page = number(request, "page", 1);
        int size = number(request, "size", 20);
        String objectId = request.queryParam("objectId").orElse(null);
        if (date != null) {
            for (String key : new String[] {"from", "to", "callsignId", "actor", "resource", "action", "keyword"}) {
                if (request.queryParam(key).isPresent()) {
                    return Mono.error(InputText.invalid("date 单日查询不能与日期范围或新增筛选混用"));
                }
            }
            return callsignId == null ? audit.forSite(actor, date, objectId, page, size)
                : audit.forInstance(actor, callsignId, date, objectId, page, size);
        }
        var query = auditRangeQuery(request);
        return callsignId == null ? audit.forSite(actor, query) : audit.forInstance(actor, callsignId, query);
    }

    private static AuditViewQuery auditViewQuery(ServerRequest request) {
        return new AuditViewQuery(auditRangeQuery(request), request.queryParam("fixedResource").orElse(null),
            request.queryParam("fixedObjectId").orElse(null), AuditViewQuery.order(request.queryParam("order").orElse(null)));
    }

    private static AuditQuery auditRangeQuery(ServerRequest request) {
        if (request.queryParam("date").isPresent()) { throw InputText.invalid("摘要查询须使用起止日期"); }
        return AuditQuery.of(request.queryParam("from").orElse(null), request.queryParam("to").orElse(null),
            request.queryParam("callsignId").orElse(null), request.queryParam("actor").orElse(null),
            request.queryParam("resource").orElse(null), request.queryParam("action").orElse(null),
            request.queryParam("objectId").orElse(null), number(request, "page", 1), number(request, "size", 20),
            request.queryParam("keyword").orElse(null));
    }

    private static QsoQuery qsoQuery(ServerRequest request) {
        return QsoQuery.of(request.queryParam("from").orElse(null), request.queryParam("to").orElse(null),
            request.queryParam("activityId").orElse(null), request.queryParam("band").orElse(null),
            request.queryParam("mode").orElse(null), request.queryParam("call").orElse(null),
            request.queryParam("keyword").orElse(null),
            number(request, "page", 1), number(request, "size", 20))
            .withTag(request.queryParam("tag").orElse(null))
            .ordered(request.queryParam("sortBy").orElse(null), request.queryParam("order").orElse(null));
    }

    private static Card.Type usage(ServerRequest request) {
        return CardQuery.type(request.queryParam("usage").orElse("QSL"));
    }

    private static CardQuery cardQuery(ServerRequest request) {
        return CardQuery.of(request.queryParam("cardDesignId").orElse(null),
            request.queryParam("stage").orElse(null),
            request.queryParam("released").orElse(null), request.queryParam("delivery").orElse(null),
            number(request, "page", 1), number(request, "size", 20),
            request.queryParam("type").orElse(null), request.queryParam("exchangeId").orElse(null),
            request.queryParam("keyword").orElse(null))
            .orderedById(request.queryParam("idOrder").orElse(null))
            .eyeballOnly(flag(request, "eyeballOnly"));
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求内容不能为空")));
    }

    private static int number(ServerRequest request, String name, int fallback) {
        try {
            return request.queryParam(name).map(Integer::parseInt).orElse(fallback);
        } catch (NumberFormatException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " 必须是整数");
        }
    }

    private static boolean flag(ServerRequest request, String name) {
        String value = request.queryParam(name).orElse("false");
        if (!value.equals("true") && !value.equals("false")) {
            throw InputText.invalid(name + " 必须是 true 或 false");
        }
        return value.equals("true");
    }

    private static Mono<ServerResponse> qsoReadResponse(Object result) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(result);
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object result) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(result);
    }
}
