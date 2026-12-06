package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardDesignOrder;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.received.ReceivedItem;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import run.halo.app.extension.Extension;
import run.halo.app.extension.Unstructured;

/** Assembles reviewed objects in dependency order. It neither writes Halo nor invents review choices. */
public final class V2MigrationTargets {
    private V2MigrationTargets() { }

    public record DesignChoice(CardDesign.Usages usages, Long countedBlankCards, int order) { }
    public record Choices(String planId, String callsign, String owner, Instant ownerAccountCreatedAt,
                          Instant confirmedAt, String confirmedQsoStationCallsign,
                          Map<String, DesignChoice> designs,
                          Map<String, V2ReceivedLinkPlanning.Choice> receivedLinks,
                          boolean deriveBands) { }
    /** Contains private business fields; never put this object in diagnostic logs. */
    public record Plan(String callsignId, List<Extension> records) {
        public Plan { records = List.copyOf(records); }
        @Override public String toString() { return "Plan[private migration targets]"; }
    }

    public static Plan assemble(List<Unstructured> sources, String browserZone, String serverZone,
                                Choices choices, Map<String, CardImage> imagesByDesignSource) {
        Objects.requireNonNull(choices, "Confirmed migration choices are required");
        String scope = InputText.required(choices.planId(), "迁移计划编号", 253);
        String call = InputText.required(choices.callsign(), "目标主呼号", 64).toUpperCase(Locale.ROOT);
        if (!call.matches("[A-Z0-9]+")) { throw InputText.invalid("目标主呼号只能包含字母和数字"); }
        String owner = InputText.required(choices.owner(), "目标所有者", 253);
        Objects.requireNonNull(choices.ownerAccountCreatedAt(), "Owner identity must be verified");
        Objects.requireNonNull(choices.confirmedAt(), "Confirmation time is required");
        Objects.requireNonNull(choices.designs(), "Design review is required");
        Objects.requireNonNull(choices.receivedLinks(), "Received links review is required");
        Objects.requireNonNull(imagesByDesignSource, "Verified image references are required");
        var preview = V2MigrationPreview.plan(sources, browserZone, serverZone);
        if (!preview.issues().isEmpty()) { throw InputText.invalid("旧数据仍有预检问题，不能生成迁移目标"); }
        if (preview.stationProfiles().size() != 1) { throw InputText.invalid("须有唯一旧台站资料，不能猜测迁移归属"); }
        var sourceIndex = new LinkedHashMap<String, Map<String, Unstructured>>();
        for (var source : sources) {
            sourceIndex.computeIfAbsent(source.getKind(), ignored -> new LinkedHashMap<>())
                .put(source.getMetadata().getName(), source);
        }
        var designSourceIds = preview.designRows().stream().map(V2MigrationPreview.DesignRow::sourceId)
            .collect(java.util.stream.Collectors.toSet());
        if (!choices.designs().keySet().equals(designSourceIds)
            || !designSourceIds.containsAll(imagesByDesignSource.keySet())) {
            throw InputText.invalid("卡款核对项与当前来源不一致");
        }
        String instanceId = id(scope, "instance");
        String activityId = id(scope, "activity");
        var targets = new ArrayList<Extension>();
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata(instanceId));
        instance.setSpec(new CallsignInstance.Spec(call, owner, activityId, true, false, owner,
            choices.confirmedAt(), owner, choices.confirmedAt(), choices.ownerAccountCreatedAt(), 0));
        instance.setCreatedBySuperuser(true);
        instance.setProfile(preview.stationProfiles().getFirst().profile());
        instance.setReceivedSequenceFloor(preview.numbering().allocatedThrough());
        targets.add(instance);
        var activity = new Activity();
        activity.setMetadata(RequestIdentity.metadata(activityId));
        activity.setSpec(new Activity.Spec(instanceId, "默认活动", true, owner, choices.confirmedAt(), owner, choices.confirmedAt()));
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), false,
            preview.stationCandidates().candidates(), Activity.Defaults.empty()));
        targets.add(activity);

        var addressTargets = new ArrayList<V2AddressBookConversion.Target>();
        var addresses = values(sourceIndex, "AddressBookEntry");
        for (var group : V2AddressBookConversion.groups(addresses)) {
            var mapping = new LinkedHashMap<String, String>();
            for (String sourceId : group.sourceIds()) { mapping.put(sourceId, id(scope, "address", sourceId)); }
            addressTargets.add(new V2AddressBookConversion.Target(group.subject(), id(scope, "profile", group.subject()), mapping));
        }
        targets.addAll(V2AddressBookConversion.convert(addresses, addressTargets));
        var bureauIds = new LinkedHashMap<String, String>();
        for (var source : values(sourceIndex, "BureauEntry")) {
            String bureauId = id(scope, "bureau", source.getMetadata().getName());
            bureauIds.put(source.getMetadata().getName(), bureauId);
            targets.add(V2BureauConversion.convert(source, bureauId));
        }
        for (var source : values(sourceIndex, "EquipmentCatalogEntry")) {
            var result = V2EquipmentConversion.convert(source, id(scope, "model", source.getMetadata().getName()));
            if (result.model() != null) { targets.add(result.model()); }
        }

        var designs = new LinkedHashMap<String, CardDesign>();
        var designRows = new ArrayList<>(preview.designRows());
        designRows.sort(Comparator.comparingInt((V2MigrationPreview.DesignRow row) -> choices.designs().get(row.sourceId()).order())
            .thenComparing(V2MigrationPreview.DesignRow::sourceId));
        for (var row : designRows) {
            var choice = choices.designs().get(row.sourceId());
            var result = V2CardDesignConversion.convert(sourceIndex.get("StationCard").get(row.sourceId()),
                new V2CardDesignConversion.Target(id(scope, "design", row.sourceId()), instanceId, choice.usages(),
                    imagesByDesignSource.get(row.sourceId()), row.occupiedCards(), row.reservedCards(), choice.countedBlankCards()));
            designs.put(row.cardVersion().strip(), result.design());
            targets.add(result.design());
        }
        var order = new CardDesignOrder();
        order.setMetadata(RequestIdentity.metadata("design-order-" + UUID.nameUUIDFromBytes(instanceId.getBytes(StandardCharsets.UTF_8))));
        order.setSpec(new CardDesignOrder.Spec(instanceId, designs.values().stream().map(value -> value.getMetadata().getName()).toList(),
            owner, choices.confirmedAt()));
        targets.add(order);
        var qsos = new LinkedHashMap<String, Qso>();
        for (var source : values(sourceIndex, "QsoRecord")) {
            String sourceId = source.getMetadata().getName();
            var qso = V2QsoConversion.convert(source, new V2QsoConversion.Target(id(scope, "qso", sourceId), instanceId,
                activityId, choices.confirmedQsoStationCallsign()), choices.deriveBands());
            qsos.put(sourceId, qso);
            targets.add(qso);
        }
        var cards = new LinkedHashMap<V2ApplicationConversion.CardKey, Card>();
        var cardsByPreviewKey = new HashMap<String, Card>();
        var occupiedQsos = new java.util.HashSet<String>();
        for (var row : preview.cardRows()) {
            var destinations = new LinkedHashMap<String, V2CardConversion.Destination>();
            for (var physical : row.cards()) {
                destinations.put(physical.cardVersion(), new V2CardConversion.Destination(
                    id(scope, "card", physical.previewKey()), designs.get(physical.cardVersion())));
            }
            var converted = V2CardConversion.convert(sourceIndex.get("CardRecord").get(row.sourceId()),
                new V2CardConversion.Target(row.sourceId(), instanceId, call, browserZone, destinations, qsos, preview.activityNames()));
            if (converted.suppression() != null) {
                var qso = qsos.get(converted.suppression().sourceQsoId());
                if (qso == null) { throw InputText.invalid("暂不发卡声明的原QSO不存在"); }
                qso.setCardSuppressed(true);
            }
            for (var value : converted.cards()) {
                var card = value.card();
                for (var qso : card.getSpec().qsoSnapshots()) {
                    if (!occupiedQsos.add(qso.qsoId())) { throw InputText.invalid("同一QSO对应多张有效卡，请先核对"); }
                }
                cards.put(new V2ApplicationConversion.CardKey(row.sourceId(), value.cardVersion()), card);
                var physical = row.cards().stream().filter(item -> item.cardVersion().equals(value.cardVersion())).findFirst().orElseThrow();
                cardsByPreviewKey.put(physical.previewKey(), card);
                targets.add(card);
            }
        }
        for (var qso : qsos.values()) {
            if (qso.getCardSuppressed() && occupiedQsos.contains(qso.getMetadata().getName())) {
                throw InputText.invalid("同一QSO同时存在实体卡与暂不发卡声明，请先核对");
            }
        }
        var received = new LinkedHashMap<String, ReceivedItem>();
        for (var number : preview.numbering().entries()) {
            var item = V2ReceivedConversion.convert(sourceIndex.get("ReceiveRecord").get(number.sourceName()),
                new V2ReceivedConversion.Target(id(scope, "received", number.sourceName()), instanceId), number, preview.activityNames());
            received.put(number.sourceName(), item);
            targets.add(item);
        }
        if (!received.keySet().containsAll(choices.receivedLinks().keySet())) { throw InputText.invalid("所选来物不在本次迁移范围"); }
        for (var row : preview.receivedLinks()) {
            var choice = choices.receivedLinks().getOrDefault(row.sourceReceivedId(), row.initialChoice());
            if (choice == null && !row.candidates().isEmpty()) { throw InputText.invalid("来物拆卡关联尚未核对完成"); }
            if (choice == null) { continue; }
            var selected = choice.selectedCardIds();
            if (selected.size() != new java.util.HashSet<>(selected).size()) {
                throw InputText.invalid("同一来物不能重复选择相同卡片");
            }
            for (var cardId : selected) {
                if (row.candidates().stream().noneMatch(value -> value.previewKey().equals(cardId))) {
                    throw InputText.invalid("所选卡片不属于这件来物的原关联候选");
                }
                var item = received.get(row.sourceReceivedId());
                var card = cardsByPreviewKey.get(cardId);
                var links = new ArrayList<>(card.getReceivedLinks());
                links.add(new Card.ReceivedLink(id(scope, "link", row.sourceReceivedId() + ":" + cardId),
                    item.getMetadata().getName(), ReceivedItem.number(item.getSpec().sequence()),
                    null, null, "迁移核对确认", owner, choices.confirmedAt(), null));
                card.setReceivedLinks(links);
            }
        }
        var deliverySources = new V2ApplicationDelivery.Sources(sourceIndex.getOrDefault("AddressBookEntry", Map.of()),
            sourceIndex.getOrDefault("BureauEntry", Map.of()), sourceIndex.getOrDefault("CardRecord", Map.of()), bureauIds);
        var appTargets = new V2ApplicationConversion.Targets(instanceId, call, ZoneId.of(serverZone), designs, qsos, cards);
        var reservedQsos = new java.util.HashSet<String>();
        for (var row : preview.applications()) {
            var sourceName = row.disposition().source();
            var source = sourceIndex.get(sourceName.kind()).get(sourceName.name());
            for (var uncreated : row.disposition().uncreatedItems()) {
                var design = designs.get(uncreated.cardVersion());
                var requiredType = sourceName.kind().equals("QslCardRequest") ? Card.Type.QSL : Card.Type.EYEBALL_ONLINE;
                if (design == null || !design.getSpec().usages().allows(requiredType)) {
                    throw InputText.invalid("卡款用途不能满足尚未建卡的申请，请核对用途选择");
                }
                if (uncreated.sourceQsoName() != null) {
                    var qso = qsos.get(uncreated.sourceQsoName());
                    if (qso == null || qso.getCardSuppressed() || occupiedQsos.contains(qso.getMetadata().getName())) {
                        throw InputText.invalid("尚未建卡申请的QSO不存在、暂不发卡或已有有效卡，请核对");
                    }
                    if (!reservedQsos.add(qso.getMetadata().getName())) {
                        throw InputText.invalid("同一QSO存在重复的待建卡申请，请先核对");
                    }
                }
            }
            var result = V2ApplicationConversion.convert(source, row.disposition(), appTargets,
                V2ApplicationDelivery.resolve(source, deliverySources));
            for (var link : result.cardLinks()) {
                var card = cards.values().stream().filter(value -> value.getMetadata().getName().equals(link.cardId())).findFirst().orElseThrow();
                if (card.getApplicationSource() != null && !card.getApplicationSource().equals(link.source())) {
                    throw InputText.invalid("一张卡片关联了多份申请，请先核对");
                }
                card.setApplicationSource(link.source());
            }
            targets.add(result.application());
        }
        // Public application settings stay absent/closed. No notification, subscription, grant or old task is replayed.
        return new Plan(instanceId, targets);
    }

    private static List<Unstructured> values(Map<String, Map<String, Unstructured>> index, String kind) {
        return List.copyOf(index.getOrDefault(kind, Map.of()).values());
    }

    private static String id(String scope, String... parts) {
        var identity = new ArrayList<String>();
        identity.add(scope);
        identity.addAll(List.of(parts));
        return "v2-" + UUID.nameUUIDFromBytes(RequestIdentity.digest(identity.toArray(String[]::new)).getBytes(StandardCharsets.UTF_8));
    }
}
