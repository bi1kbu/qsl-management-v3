package com.bi1kbu.qsl.application;

import static com.bi1kbu.qsl.reference.ReferenceAudit.conflict;

import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.cardbuild.CardBuildPlanning;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Inspects saved conversion facts and regroups only cards that have not been created or ended. */
final class ApplicationFulfilmentPlanning {
    private ApplicationFulfilmentPlanning() { }

    record Saved(List<ApplicationAllocation> allocations, Set<Integer> createdItems, Set<Integer> endedItems) {
        Saved {
            allocations = List.copyOf(allocations);
            createdItems = Set.copyOf(createdItems);
            endedItems = Set.copyOf(endedItems);
        }

        List<ApplicationAllocation> uncreated() {
            return allocations.stream()
                .filter(item -> !createdItems.contains(item.number()) && !endedItems.contains(item.number()))
                .toList();
        }

        Set<String> uncreatedDesignIds() {
            return uncreated().stream().map(ApplicationAllocation::cardDesignId).collect(Collectors.toUnmodifiableSet());
        }
    }

    static Saved inspect(CardApplication application, List<Card> cards) {
        String id = application.getMetadata().getName();
        String scope = application.getSpec().callsignId();
        var allocations = new LinkedHashMap<Integer, ApplicationAllocation>();
        for (var item : application.getAllocations()) {
            if (item.number() < 1 || allocations.putIfAbsent(item.number(), item) != null) {
                throw conflict("申请预占分项编号无效或重复，请核对原计划");
            }
        }
        var created = new HashMap<Integer, Card>();
        for (var card : cards) {
            var source = card.getApplicationSource();
            if (source == null || card.getSpec() == null || !scope.equals(card.getSpec().callsignId())
                || !id.equals(source.applicationId()) || card.getMetadata() == null
                || card.getMetadata().getName() == null || card.getMetadata().getName().isBlank()) {
                throw conflict("已建卡的实例或申请来源无效，请核对真实卡片");
            }
            var allocation = allocations.get(source.item());
            if (allocation == null || !allocation.cardDesignId().equals(card.getSpec().cardDesignId())
                || !allocation.commandId(id).equals(source.commandId())) {
                throw conflict("已建卡的卡款、分项或转换身份与原计划不一致");
            }
            if (created.putIfAbsent(source.item(), card) != null) {
                throw conflict("同一申请分项对应多张真实卡片，请核对转换身份");
            }
        }
        var resultNumbers = new HashSet<Integer>();
        var ended = new HashSet<Integer>();
        for (var result : application.getItemResults()) {
            if (!allocations.containsKey(result.number()) || !resultNumbers.add(result.number())) {
                throw conflict("申请办理结果的分项编号不属于原计划或重复");
            }
            var card = created.get(result.number());
            if (result.state() == ApplicationFulfilment.ItemState.CREATED) {
                if (card == null || !Objects.equals(result.cardId(), card.getMetadata().getName())) {
                    throw conflict("已创建结果缺少对应真实卡片或卡片编号不一致");
                }
            } else if (result.state() == ApplicationFulfilment.ItemState.ENDED) {
                if (card != null) { throw conflict("已结束分项仍有真实卡片，不能释放该项预占"); }
                ended.add(result.number());
            } else {
                throw conflict("申请办理结果状态无效，请核对原结果");
            }
        }
        return new Saved(application.getAllocations(), created.keySet(), ended);
    }

    static List<ApplicationAllocation> regroup(Saved saved, Map<String, Long> capacities) {
        var remaining = saved.uncreated();
        if (remaining.isEmpty()) { return saved.allocations(); }
        if (remaining.stream().anyMatch(item -> item.qsos().isEmpty())) {
            throw conflict("待建QSL分项缺少冻结通联，不能重新合卡或释放预占");
        }
        List<QslApplicationPlanning.PlannedCard> grouped;
        try {
            grouped = QslApplicationPlanning.plan(remaining.stream().flatMap(item -> item.qsos().stream()
                .map(qso -> new QslApplicationPlanning.Selection(item.cardDesignId(),
                    new CardBuildPlanning.Candidate(qso, null)))).toList(), capacities);
        } catch (IllegalArgumentException error) {
            throw conflict("申请合卡计划无法生成：" + error.getMessage());
        }
        var reserved = remaining.stream().collect(Collectors.groupingBy(ApplicationAllocation::cardDesignId,
            Collectors.counting()));
        var planned = new HashMap<String, Integer>();
        for (var item : grouped) {
            if (item.exclusionReason() != null) {
                throw conflict("申请通联未满足合卡条件：" + item.exclusionReason());
            }
            int count = planned.merge(item.cardDesignId(), 1, Integer::sum);
            if (count > reserved.getOrDefault(item.cardDesignId(), 0L)) {
                throw conflict("重新合卡需要增加申请预占，请核对当前卡款容量和原计划");
            }
        }
        boolean unchanged = remaining.size() == grouped.size();
        for (int i = 0; unchanged && i < remaining.size(); i++) {
            var previous = remaining.get(i);
            var next = grouped.get(i);
            unchanged = previous.cardDesignId().equals(next.cardDesignId()) && previous.qsos().equals(next.qsos());
        }
        if (unchanged) { return saved.allocations(); }

        var result = new ArrayList<ApplicationAllocation>();
        saved.allocations().stream()
            .filter(item -> saved.createdItems().contains(item.number()) || saved.endedItems().contains(item.number()))
            .forEach(result::add);
        long number = saved.allocations().stream().mapToInt(ApplicationAllocation::number).max().orElse(0);
        for (var item : grouped) {
            if (++number > Integer.MAX_VALUE) { throw conflict("申请分项编号已达到上限，不能生成新的合卡计划"); }
            result.add(new ApplicationAllocation((int) number, item.cardDesignId(), item.qsos()));
        }
        return List.copyOf(result);
    }
}
