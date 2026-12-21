package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.between;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.TableOrder;
import com.bi1kbu.qsl.qso.CallsignSubject;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import org.springframework.data.domain.Sort;
import run.halo.app.extension.ListOptions;

record PrintCardQuery(String cardDesignId, Card.Stage stage, Card.Type type, String keyword,
                      LocalDate from, LocalDate to, Sort order, int page, int size) {
    static PrintCardQuery of(String design, String stage, String type, String keyword,
                             String from, String to, String idOrder, int page, int size) {
        var start = date(from);
        var end = date(to);
        if (start != null && end != null && start.isAfter(end)) {
            throw InputText.invalid("创建起始日期不能晚于结束日期");
        }
        var order = idOrder == null ? TableOrder.by("recordCreatedAt", Sort.Direction.DESC)
            : TableOrder.by("metadata.name", TableOrder.direction(idOrder));
        return new PrintCardQuery(InputText.optional(design, "卡款编号", 128),
            CardQuery.stage(stage), CardQuery.type(type), CardQuery.searchKeyword(keyword),
            start, end, order, page, size);
    }

    private static LocalDate date(String value) {
        if (value == null) { return null; }
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw InputText.invalid("创建日期须为 YYYY-MM-DD");
        }
        try { return LocalDate.parse(value); }
        catch (DateTimeParseException error) { throw InputText.invalid("创建日期无效"); }
    }

    ListOptions options(String callsignId) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
            .andQuery(equal("spec.stage", stage.name()))
            .andQuery(equal("spec.deleted", "false"))
            .andQuery(equal("spec.released", "false"))
            .andQuery(equal("voided", "false"))
            .andQuery(equal("preissuedBlank", "false"));
        if (cardDesignId != null) { options.andQuery(equal("spec.cardDesignId", cardDesignId)); }
        if (type != null) { options.andQuery(equal("type", type.name())); }
        if (keyword != null) {
            options.andQuery(or(contains("metadata.name", keyword),
                contains("counterpartCallSubjectSearch", CallsignSubject.searchTerm(keyword))));
        }
        if (from != null || to != null) {
            // recordCreatedAt has nine fractional digits in UTC. Unknown dates have an empty key.
            options.andQuery(between("recordCreatedAt",
                (from == null ? "0000-01-01" : from) + "T00:00:00.000000000Z", true,
                (to == null ? "9999-12-31" : to) + "T23:59:59.999999999Z", true));
        }
        return options.build();
    }
}
