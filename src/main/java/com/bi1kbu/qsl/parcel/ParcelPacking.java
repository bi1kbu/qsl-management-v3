package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.Bureau;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Validates the explicit packing selection and snapshots a selected official bureau. */
final class ParcelPacking {
    private final ReactiveExtensionClient client;
    ParcelPacking(ReactiveExtensionClient client) { this.client = client; }

    record Selection(String callsignId, String recipientCallsign, String email,
                     List<ParcelModels.CardReference> cards) { }

    List<Selection> selections(String scope, List<ParcelModels.GroupInput> inputs) {
        if (inputs == null || inputs.isEmpty()) { throw InputText.invalid("须选择至少一张已制卡片"); }
        var keys = new HashSet<String>();
        var cardIds = new HashSet<String>();
        var result = new ArrayList<Selection>();
        for (var input : inputs) {
            if (input == null || input.cards() == null || input.cards().isEmpty()) {
                throw InputText.invalid("确认组须包含卡片");
            }
            String owner = input.callsignId() == null && scope != null ? scope
                : InputText.required(input.callsignId(), "发起实例", 253);
            if (scope != null && !scope.equals(owner)) { throw forbidden(); }
            String recipient = ParcelService.recipientCallsign(input.recipientCallsign());
            if (!keys.add(owner + ":" + recipient)) { throw InputText.invalid("同实例及接收主呼号只能有一个本次确认组"); }
            var references = new ArrayList<ParcelModels.CardReference>();
            for (var card : input.cards()) {
                if (card == null) { throw InputText.invalid("卡片选择不能为空"); }
                String id = InputText.required(card.cardId(), "卡片编号", 128);
                if (card.cardVersion() == null || card.cardVersion() < 0) { throw InputText.invalid("须提供当前卡片版本"); }
                if (!cardIds.add(id)) { throw InputText.invalid("同一卡片不能重复选择"); }
                references.add(new ParcelModels.CardReference(id, card.cardVersion()));
            }
            result.add(new Selection(owner, recipient, email(input.email()), List.copyOf(references)));
        }
        return List.copyOf(result);
    }

    Mono<Parcel.BureauSnapshot> bureau(Parcel.Route route, String id, Long version,
                                        Parcel.BureauSnapshot retained) {
        if (route == null) { return Mono.error(InputText.invalid("须选择DIRECT或BUREAU路线")); }
        if (route == Parcel.Route.DIRECT) {
            if (id != null || version != null) { return Mono.error(InputText.invalid("个人直邮不能指定卡片局")); }
            return Mono.empty();
        }
        String checked = InputText.required(id, "正式卡片局", 253);
        if (version == null || version < 0) { return Mono.error(InputText.invalid("须提供卡片局版本")); }
        // A snapshot-only correction does not require the old directory entry to remain selectable.
        if (retained != null && retained.id().equals(checked) && retained.version().equals(version)) {
            return Mono.just(retained);
        }
        return client.fetch(Bureau.class, checked).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND, "正式卡片局不存在")))
            .map(value -> {
                if (!value.getSpec().enabled() || value.getSpec().deleted() || value.getPendingAudit() != null) {
                    throw conflict("卡片局须启用、未删除且审计完整");
                }
                if (!Objects.equals(version, value.getMetadata().getVersion())) {
                    throw conflict("卡片局已修改，请重新读取候选后核对");
                }
                return new Parcel.BureauSnapshot(checked, version, value.getSpec().name());
            });
    }

    static String email(String value) {
        String checked = InputText.optional(value, "本组邮箱", 320);
        if (checked != null && !checked.matches("[^\\s@]+@[^\\s@]+")) {
            throw InputText.invalid("邮箱须包含完整的用户名和域名，且不能含空白");
        }
        return checked;
    }

    static String digest(List<Selection> groups) {
        var values = new ArrayList<String>();
        groups.stream().sorted(java.util.Comparator.comparing(Selection::callsignId)
            .thenComparing(Selection::recipientCallsign)).forEach(group -> {
                values.add(group.callsignId()); values.add(group.recipientCallsign()); values.add(group.email());
                group.cards().stream().sorted(java.util.Comparator.comparing(ParcelModels.CardReference::cardId))
                    .forEach(card -> { values.add(card.cardId()); values.add(card.cardVersion().toString()); });
            });
        return RequestIdentity.digest(values.toArray(String[]::new));
    }
    static ResponseStatusException forbidden() { return new ResponseStatusException(HttpStatus.FORBIDDEN, "跨实例包裹仅超管可整体办理"); }
    static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
