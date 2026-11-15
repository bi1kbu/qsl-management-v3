package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.cardbuild.CardBuildPlanning;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Plans requested designs using the same full-callsign and capacity rules as QSL creation. */
public final class QslApplicationPlanning {
    public static final int MAX_QSOS = 20;

    private QslApplicationPlanning() { }

    public record Selection(String cardDesignId, CardBuildPlanning.Candidate candidate) { }

    public record PlannedCard(int number, String cardDesignId,
                              List<CardBuildTask.QsoHint> qsos, String exclusionReason) {
        public PlannedCard { qsos = List.copyOf(qsos); }
    }

    // The caller resolves authorized, current QSO/design data. Planning does not reserve stock.
    public static List<PlannedCard> plan(List<Selection> selections, Map<String, Long> capacities) {
        if (selections.isEmpty() || selections.size() > MAX_QSOS) {
            throw new IllegalArgumentException("一次实体QSL申请须选择1～20条通联记录");
        }
        var ids = new HashSet<String>();
        var designs = new LinkedHashMap<String, List<CardBuildPlanning.Candidate>>();
        for (var selection : selections) {
            if (!ids.add(selection.candidate().qso().qsoId())) {
                throw new IllegalArgumentException("同一通联记录不能在申请中重复选择");
            }
            designs.computeIfAbsent(selection.cardDesignId(), ignored -> new ArrayList<>())
                .add(selection.candidate());
        }

        var result = new ArrayList<PlannedCard>();
        for (var design : designs.entrySet()) {
            Long capacity = capacities.get(design.getKey());
            if (capacity == null) {
                throw new IllegalArgumentException("缺少申请卡款的当前通联容量，请重新核对");
            }
            for (var card : CardBuildPlanning.group(design.getValue(), capacity)) {
                result.add(new PlannedCard(result.size() + 1, design.getKey(), card.qsos(),
                    card.exclusionReason()));
            }
        }
        return List.copyOf(result);
    }
}
