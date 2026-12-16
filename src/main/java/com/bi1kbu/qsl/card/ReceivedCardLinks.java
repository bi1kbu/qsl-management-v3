package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Association queries and rules. Every caller owns Card -> Received operations; this class never locks or writes. */
@Component
public class ReceivedCardLinks {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;

    public ReceivedCardLinks(ReactiveExtensionClient client, CallsignService callsigns) {
        this.client = client;
        this.callsigns = callsigns;
    }

    public record PreparedLink(ReceivedItem received, Card.ReceivedLink link,
                               List<ReceivedCardModels.Difference> differences, boolean managementRequired) { }

    public Mono<ReceivedItem> received(String scope, String id) {
        return Mono.defer(() -> client.fetch(ReceivedItem.class, InputText.required(id, "收到实物ID", 128)))
            .filter(value -> scope.equals(value.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此收到实物记录")));
    }

    public Mono<List<Card>> forReceived(String scope, String id, boolean current) {
        return client.listAll(Card.class, ListOptions.builder().andQuery(equal("spec.callsignId", scope))
                .andQuery(equal(current ? "currentReceivedIds" : "allReceivedIds", id)).build(),
                Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")))
            .collectList().map(cards -> {
                for (var card : cards) {
                    if (!scope.equals(card.getSpec().callsignId())
                        || !(current ? card.currentReceivedIds() : card.allReceivedIds()).contains(id)) {
                        throw unavailable("来物关联索引与卡片事实不一致，须人工核对");
                    }
                    if (card.ownsCurrentRelations() && card.getReceivedLinks().stream()
                        .filter(link -> id.equals(link.receivedItemId()) && link.unlink() == null).count() > 1) {
                        throw unavailable("同一卡片与来物存在重复当前关联，须人工核对");
                    }
                }
                return cards;
            }).onErrorMap(error -> error instanceof ResponseStatusException ? error
                : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "来物关联索引不可用，不能继续办理", error));
    }

    public Mono<Boolean> managementRequired(String scope, String id) {
        return forReceived(scope, id, false).map(cards -> requiresManagement(cards, id));
    }

    public Mono<Void> requireNoPendingMove(String scope, String cardId) {
        return client.listAll(ReceivedItem.class, ListOptions.builder().andQuery(equal("spec.callsignId", scope))
                .andQuery(equal("pendingReceivedMoveCards", cardId)).build(), Sort.unsorted())
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "无法查询来物关联迁移状态，请稍后重试", error))
            .hasElements().flatMap(pending -> pending ? Mono.error(conflict("卡片有待续办的来物关联迁移")) : Mono.empty());
    }

    public static void requireNoPendingMove(ReceivedItem item) {
        if (item.pendingMove() != null) { throw conflict("此来物有待续办的关联移动"); }
    }

    public Mono<PreparedLink> prepareNewCard(Actor actor, String scope, Card card, String receivedId,
                                            Long receivedVersion, String requestId, String reason) {
        return prepare(actor, scope, card, receivedId, receivedVersion, requestId, reason, null,
            card.getSpec().createdAt());
    }

    Mono<PreparedLink> prepare(Actor actor, String scope, Card card, String receivedId, Long receivedVersion,
                               String requestId, String reason, Long cardVersion, Instant at) {
        RequestIdentity.name("received-link", card.getMetadata().getName(), requestId);
        String explanation = InputText.optional(reason, "关联原因", 2000);
        if (!scope.equals(card.getSpec().callsignId())) { throw conflict("来物和卡片必须属于同一实例"); }
        requireLinkable(card, receivedId);
        return callsigns.requireOperation(actor, scope, PermissionNode.P03).flatMap(instance -> {
            if (instance.getSpec().blocked()) { throw forbidden("封锁实例不能办理关联业务"); }
            return received(scope, receivedId);
        }).flatMap(value -> {
            requireReceivedVersion(value, receivedVersion);
            requireNoPendingMove(value);
            return forReceived(scope, receivedId, false).flatMap(history -> {
                requireUnused(history, receivedId, requestId);
                boolean management = requiresManagement(history, receivedId);
                var differences = differences(value.getSpec().fields(), card);
                if (management || !differences.isEmpty()) { InputText.required(explanation, "关联原因", 2000); }
                return (management ? callsigns.requireManagement(actor, scope, PermissionNode.P03).then() : Mono.<Void>empty())
                    .thenReturn(new PreparedLink(value, new Card.ReceivedLink(requestId, receivedId,
                        ReceivedItem.number(value.getSpec().sequence()), cardVersion, receivedVersion,
                        explanation, actor.username(), at, null), differences, management));
            });
        });
    }

    static void requireLinkable(Card card, String receivedId) {
        if (card.getSpec().released() || card.getSpec().deleted() || card.voided()) {
            throw conflict("已释放、作废或已删除的卡片不能建立新关联");
        }
        if (card.isPreissuedBlank()) { throw conflict("预制空白卡须完成发卡绑定后才能关联收到实物"); }
        if (card.getPendingAudit() != null) { throw conflict("卡片尚有审计待补记，请先补记"); }
        if (card.currentReceivedIds().contains(receivedId)) { throw conflict("此来物和卡片已有当前关联"); }
    }

    static boolean manuallyEnded(Card card, String receivedId) {
        return card.getReceivedLinks().stream().anyMatch(link -> receivedId.equals(link.receivedItemId()) && link.unlink() != null);
    }

    Mono<Void> requireUnusedRequest(String scope, String receivedId, String requestId) {
        return forReceived(scope, receivedId, false).doOnNext(history -> requireUnused(history, receivedId, requestId)).then();
    }

    static boolean requiresManagement(List<Card> history, String receivedId) {
        var endings = new ArrayList<AssociationEnd>();
        for (var card : history) {
            for (var link : card.getReceivedLinks()) {
                if (!receivedId.equals(link.receivedItemId())) { continue; }
                if (link.unlink() != null) {
                    // A later release of this old card cannot change how this association ended.
                    endings.add(new AssociationEnd(link.unlink().at(), true));
                } else if (card.getSpec().released()) {
                    if (card.getSpec().release() == null) { throw unavailable("关联卡片的释放事实缺失，须人工核对"); }
                    endings.add(new AssociationEnd(card.getSpec().release().at(), false));
                } else if (card.voided()) {
                    endings.add(new AssociationEnd(card.getVoiding().at(), false));
                } else {
                    // With another current card, adding a different pair is an ordinary new association.
                    return false;
                }
            }
        }
        if (endings.isEmpty()) { return false; }
        if (endings.stream().anyMatch(end -> end.at() == null)) { throw unavailable("关联结束时间缺失，须人工核对"); }
        var latest = endings.stream().max(java.util.Comparator.comparing(AssociationEnd::at)).orElseThrow();
        if (endings.stream().anyMatch(end -> end.at().equals(latest.at()) && end.manual() != latest.manual())) {
            throw unavailable("最近关联的结束事实顺序不明确，须人工核对");
        }
        return latest.manual();
    }

    private record AssociationEnd(Instant at, boolean manual) { }

    private static void requireUnused(List<Card> history, String receivedId, String requestId) {
        boolean used = history.stream().flatMap(card -> card.getReceivedLinks().stream())
            .filter(link -> receivedId.equals(link.receivedItemId())).anyMatch(link -> requestId.equals(link.requestId())
                || (link.unlink() != null && requestId.equals(link.unlink().requestId())));
        if (used) { throw conflict("此请求编号已用于来物的其他关联内容，请使用原请求核对结果"); }
    }

    public static void requireReceivedVersion(ReceivedItem item, Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前收到实物版本"); }
        if (!version.equals(item.getMetadata().getVersion())) { throw conflict("收到实物已修改，请重新读取"); }
        if (item.isSoftDeleted()) { throw conflict("已删除的来物不能建立新关联"); }
        if (item.getPendingAudit() != null) { throw conflict("收到实物尚有审计待补记，请先补记"); }
    }

    public Mono<Void> requireCardEdit(Card before, Card after) {
        if (before.type() == after.type() && before.counterparts().equals(after.counterparts())) { return Mono.empty(); }
        return requireNoPendingMove(before.getSpec().callsignId(), before.getMetadata().getName())
            .thenMany(Flux.fromIterable(before.currentReceivedIds()).concatMap(id -> received(before.getSpec().callsignId(), id)
                .doOnNext(item -> requireNoNewDifferences(differences(item.getSpec().fields(), before),
                    differences(item.getSpec().fields(), after))))).then();
    }

    public Mono<Void> requireReceivedEdit(ReceivedItem before, ReceivedFields after) {
        var fields = before.getSpec().fields();
        if (fields.kind() == after.kind() && Objects.equals(key(fields.call()), key(after.call()))) { return Mono.empty(); }
        return forReceived(before.getSpec().callsignId(), before.getMetadata().getName(), true)
            .doOnNext(cards -> cards.forEach(card -> requireNoNewDifferences(differences(fields, card), differences(after, card))))
            .then();
    }

    private static void requireNoNewDifferences(List<ReceivedCardModels.Difference> before,
                                               List<ReceivedCardModels.Difference> after) {
        if (!before.containsAll(after)) { throw conflict("更正将使当前关联出现新的类型或呼号差异，请先解除关联再更正"); }
    }

    public static List<ReceivedCardModels.Difference> differences(ReceivedFields fields, Card card) {
        var differences = new ArrayList<ReceivedCardModels.Difference>();
        boolean qsl = card.type() == Card.Type.QSL;
        if ((fields.kind() == ReceivedItem.Kind.QSL && !qsl)
            || (fields.kind() == ReceivedItem.Kind.EYEBALL && qsl)) {
            differences.add(new ReceivedCardModels.Difference("type", fields.kind().name(), card.type().name()));
        }
        var counterparts = card.counterparts();
        String expected = fields.callSubject();
        if (expected == null || counterparts.isEmpty() || counterparts.stream().anyMatch(value -> !expected.equals(value.subject()))) {
            String actual = counterparts.isEmpty() ? null : String.join(" / ", counterparts.stream()
                .map(value -> describeSubject(value.call(), value.subject())).toList());
            differences.add(new ReceivedCardModels.Difference("call", describeSubject(fields.call(), expected), actual));
        }
        return List.copyOf(differences);
    }

    public static List<String> calls(Card card) {
        return card.counterparts().stream().map(value -> key(value.call())).filter(Objects::nonNull).distinct().sorted().toList();
    }

    public static String searchableSubjects(Card card) {
        return String.join("\0", card.counterpartSubjects().stream().sorted().toList());
    }

    private static String describeSubject(String call, String subject) {
        if (subject != null) { return subject; }
        String actual = key(call);
        return actual == null ? "（呼号缺失）" : actual + "（呼号主体未知）";
    }

    public static String key(String value) { return value == null || value.isBlank() ? null : value.trim().toUpperCase(Locale.ROOT); }
    static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    static ResponseStatusException unavailable(String message) { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message); }
    static ResponseStatusException forbidden(String message) { return new ResponseStatusException(HttpStatus.FORBIDDEN, message); }
}
