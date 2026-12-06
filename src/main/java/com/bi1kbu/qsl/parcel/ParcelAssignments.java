package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** The immutable group is the sole owner of a card's chosen final main callsign. */
final class ParcelAssignments {
    private final ReactiveExtensionClient client;
    ParcelAssignments(ReactiveExtensionClient client) { this.client = client; }

    Mono<String> recipient(String owner, String cardId) {
        return client.listAll(Parcel.class, ListOptions.builder().andQuery(equal("allCardIds", cardId)).build(), Sort.by("metadata.name"))
            .collectList().flatMap(history -> Mono.justOrEmpty(recipient(owner, cardId, history)))
            .onErrorMap(error -> error instanceof ResponseStatusException ? error
                : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "卡片寄送历史索引不可用，不能打包", error));
    }

    static String recipient(String owner, String cardId, List<Parcel> history) {
        String recipient = null;
        for (var parcel : history) {
            var groupIds = new HashSet<String>();
            parcel.getAssignments().stream().filter(value -> value.cardId().equals(cardId)).forEach(value -> groupIds.add(value.groupId()));
            parcel.getSpec().groups().stream().filter(group -> group.cardIds().contains(cardId)).forEach(group -> groupIds.add(group.groupId()));
            if (groupIds.isEmpty()) { throw unavailable("卡片历史包裹索引与成员事实不一致"); }
            for (String groupId : groupIds) {
                var group = parcel.getSpec().groups().stream().filter(value -> value.groupId().equals(groupId)).findFirst()
                    .orElseThrow(() -> unavailable("卡片历史确认组缺失，不能重新选择主呼号"));
                if (!Objects.equals(owner, group.callsignId())) { throw unavailable("卡片历史包裹实例不一致"); }
                String chosen = group.recipientCallsign();
                if (chosen == null || chosen.isBlank() || (recipient != null && !recipient.equals(chosen))) {
                    throw unavailable("卡片历史确认组接收呼号不一致，请人工核对");
                }
                recipient = chosen;
            }
        }
        return recipient;
    }

    static void requireSameRecipient(String previous, String recipient) {
        if (!previous.equals(recipient)) {
            throw ParcelPacking.conflict("此卡已选定其他最终接收主呼号；须作废旧实物、修正来源后重新建卡，不能重新分组绕过");
        }
    }

    static List<Parcel.Assignment> capture(Parcel parcel) {
        var result = new ArrayList<>(parcel.getAssignments());
        for (var group : parcel.getSpec().groups()) {
            for (String id : group.cardIds()) {
                var value = new Parcel.Assignment(id, group.groupId());
                if (!result.contains(value)) { result.add(value); }
            }
        }
        return List.copyOf(result);
    }
    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }
}
