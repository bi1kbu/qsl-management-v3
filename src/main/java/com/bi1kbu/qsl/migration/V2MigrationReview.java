package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.card.Card;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Saved review choices remain separate from the immutable, confirmed execution plan. */
public final class V2MigrationReview {
    private V2MigrationReview() { }

    public enum Step { SCOPE, TARGET, DESIGNS, LINKS, FINAL }

    public record Values(String callsign, String confirmedQsoStationCallsign,
                         Map<String, V2MigrationTargets.DesignChoice> designs,
                         Map<String, V2ReceivedLinkPlanning.Choice> receivedLinks,
                         Boolean confirmSnapshots, Boolean confirmIgnored) {
        public Values {
            // Each wizard request contains only its current step; omitted confirmations remain unconfirmed.
            confirmSnapshots = Boolean.TRUE.equals(confirmSnapshots);
            confirmIgnored = Boolean.TRUE.equals(confirmIgnored);
            designs = immutable(designs);
            receivedLinks = immutable(receivedLinks);
        }
        static Values empty() { return new Values(null, null, null, null, false, false); }
    }

    public record Draft(Values values, List<Step> confirmedSteps, Step nextStep) {
        public Draft { confirmedSteps = List.copyOf(confirmedSteps); }
    }

    public static Draft save(Draft previous, Step step, Values input, V2MigrationPreview.Preview preview) {
        if (step == null || input == null) { throw conflict("请提供当前核对步骤和资料"); }
        var confirmed = EnumSet.noneOf(Step.class);
        if (previous != null) { confirmed.addAll(previous.confirmedSteps()); }
        for (var required : Step.values()) {
            if (required == step) { break; }
            if (!confirmed.contains(required)) { throw conflict("请先完成前面的核对步骤"); }
        }
        Values old = previous == null ? Values.empty() : previous.values();
        Values values;
        boolean changed;
        switch (step) {
            case SCOPE -> {
                if (!input.confirmIgnored()) { throw conflict("请确认迁入范围及未制空白活动卡的排除结果"); }
                if (!preview.issues().isEmpty() || !preview.counts().classificationComplete()) {
                    throw conflict("旧数据仍有预检问题，请处理后重新预览");
                }
                values = new Values(old.callsign(), old.confirmedQsoStationCallsign(), old.designs(),
                    old.receivedLinks(), old.confirmSnapshots(), true);
                changed = !old.confirmIgnored();
            }
            case TARGET -> {
                String call = InputText.required(input.callsign(), "目标主呼号", 64).toUpperCase(Locale.ROOT);
                if (!call.matches("[A-Z0-9]+")) { throw InputText.invalid("目标主呼号只能包含字母和数字"); }
                String qsoCall = resolveQsoStationCallsign(preview.sourceQsoCallsign(), input.confirmedQsoStationCallsign());
                values = new Values(call, qsoCall, old.designs(), old.receivedLinks(),
                    old.confirmSnapshots(), old.confirmIgnored());
                changed = !Objects.equals(old.callsign(), call)
                    || !Objects.equals(old.confirmedQsoStationCallsign(), qsoCall);
            }
            case DESIGNS -> {
                validateDesigns(preview, input.designs());
                boolean orderChanged = old.designs() == null || input.designs().entrySet().stream()
                    .anyMatch(row -> old.designs().get(row.getKey()) == null
                        || old.designs().get(row.getKey()).order() != row.getValue().order());
                if (orderChanged) { confirmed.remove(Step.LINKS); }
                values = new Values(old.callsign(), old.confirmedQsoStationCallsign(), input.designs(),
                    old.receivedLinks(), old.confirmSnapshots(), old.confirmIgnored());
                changed = !Objects.equals(old.designs(), input.designs());
            }
            case LINKS -> {
                validateLinks(preview, input.receivedLinks());
                values = new Values(old.callsign(), old.confirmedQsoStationCallsign(), old.designs(),
                    input.receivedLinks(), old.confirmSnapshots(), old.confirmIgnored());
                changed = !Objects.equals(old.receivedLinks(), input.receivedLinks());
            }
            case FINAL -> {
                if (!input.confirmSnapshots()) { throw conflict("请确认使用当前QSO生成独立卡面快照"); }
                values = new Values(old.callsign(),
                    resolveQsoStationCallsign(preview.sourceQsoCallsign(), old.confirmedQsoStationCallsign()), old.designs(),
                    old.receivedLinks(), true, old.confirmIgnored());
                changed = false;
            }
            default -> throw conflict("核对步骤无效");
        }
        if (changed) {
            confirmed.remove(Step.FINAL);
            values = new Values(values.callsign(), values.confirmedQsoStationCallsign(), values.designs(),
                values.receivedLinks(), false, values.confirmIgnored());
        }
        confirmed.add(step);
        Step next = java.util.Arrays.stream(Step.values()).filter(value -> !confirmed.contains(value))
            .findFirst().orElse(Step.FINAL);
        return new Draft(values, List.copyOf(confirmed), next);
    }

    static String resolveQsoStationCallsign(String source, String manual) {
        if (source != null) { return source; }
        return manual == null ? null : InputText.required(manual, "用于补齐的我方完整呼号", 64);
    }

    public static Map<String, V2StockReconciliation.Result> stocks(V2MigrationPreview.Preview preview, Draft draft) {
        if (draft == null || draft.values().designs() == null) { return Map.of(); }
        var result = new LinkedHashMap<String, V2StockReconciliation.Result>();
        for (var row : preview.designRows()) {
            var choice = draft.values().designs().get(row.sourceId());
            if (choice != null && row.occupiedCards() != null && row.reservedCards() != null) {
                result.put(row.sourceId(), V2StockReconciliation.reconcile(row.sourceBase(), row.occupiedCards(),
                    row.reservedCards(), choice.countedBlankCards()));
            }
        }
        return Map.copyOf(result);
    }

    public static void requireConfirmed(Draft draft, Values input) {
        if (draft == null || !draft.confirmedSteps().containsAll(List.of(Step.values()))
            || !draft.values().confirmIgnored() || !draft.values().confirmSnapshots()) {
            throw conflict("请先逐步保存并确认全部迁移核对资料");
        }
        Values values = draft.values();
        if (!Objects.equals(values.callsign(), input.callsign())
            || !Objects.equals(values.confirmedQsoStationCallsign(), input.confirmedQsoStationCallsign())
            || !Objects.equals(values.designs(), input.designs())
            || !Objects.equals(values.receivedLinks(), input.receivedLinks())
            || !input.confirmSnapshots()) {
            throw conflict("提交内容与已保存的核对草稿不同，请返回对应步骤重新保存");
        }
    }

    private static void validateDesigns(V2MigrationPreview.Preview preview,
                                        Map<String, V2MigrationTargets.DesignChoice> designs) {
        Set<String> ids = preview.designRows().stream().map(V2MigrationPreview.DesignRow::sourceId).collect(Collectors.toSet());
        if (designs == null || !ids.equals(designs.keySet()) || designs.values().stream().anyMatch(Objects::isNull)) {
            throw conflict("卡款核对项与当前来源不一致");
        }
        for (var row : preview.designRows()) {
            var choice = designs.get(row.sourceId());
            if (choice.usages() == null) { throw conflict("请核对卡款可用类型"); }
            if (row.occupiedCards() == null || row.reservedCards() == null) { throw conflict("卡款占量尚未核实，请重新预览"); }
            var result = V2StockReconciliation.reconcile(row.sourceBase(), row.occupiedCards(), row.reservedCards(),
                choice.countedBlankCards());
            if (result.problem() != null) { throw conflict("卡款库存核对未通过（" + result.problem().name() + "）"); }
            for (var application : preview.applications()) {
                var plan = application.disposition();
                if (plan.uncreatedItems().stream().anyMatch(item -> row.cardVersion().equals(item.cardVersion()))
                    && !choice.usages().allows("ExchangeRequest".equals(plan.source().kind())
                        ? Card.Type.EYEBALL_ONLINE : Card.Type.QSL)) {
                    throw conflict("卡款可用类型不支持已有申请预占，请核对后再保存");
                }
            }
        }
    }

    private static void validateLinks(V2MigrationPreview.Preview preview,
                                      Map<String, V2ReceivedLinkPlanning.Choice> choices) {
        var ids = preview.receivedLinks().stream().map(V2MigrationPreview.ReceivedLink::sourceReceivedId)
            .collect(Collectors.toSet());
        if (choices == null || !ids.containsAll(choices.keySet()) || choices.values().stream().anyMatch(Objects::isNull)) {
            throw conflict("收到实物关联核对项与当前来源不一致");
        }
        for (var row : preview.receivedLinks()) {
            var choice = choices.getOrDefault(row.sourceReceivedId(), row.initialChoice());
            if (choice == null && !row.candidates().isEmpty()) { throw conflict("来物拆卡关联尚未核对完成"); }
            if (choice != null) {
                var selected = choice.selectedCardIds();
                if (selected.size() != new java.util.HashSet<>(selected).size()) {
                    throw conflict("同一来物不能重复选择相同卡片");
                }
                if (selected.stream().anyMatch(id -> row.candidates().stream()
                    .noneMatch(card -> card.previewKey().equals(id)))) {
                    throw conflict("选择的卡片不是该来物的原关联候选");
                }
            }
        }
    }

    private static <T> Map<String, T> immutable(Map<String, T> values) {
        return values == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
