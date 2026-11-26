package com.bi1kbu.qsl.api;

import org.springframework.data.domain.Sort;

public final class TableOrder {
    private TableOrder() { }

    public static Sort.Direction direction(String value) {
        if (value == null) { return Sort.Direction.DESC; }
        return switch (value) {
            case "ASC" -> Sort.Direction.ASC;
            case "DESC" -> Sort.Direction.DESC;
            default -> throw InputText.invalid("排序方向须为 ASC 或 DESC");
        };
    }

    public static Sort by(String field, Sort.Direction direction) {
        var order = new Sort.Order(direction, field);
        return field.equals("metadata.name") ? Sort.by(order) : Sort.by(order, Sort.Order.asc("metadata.name"));
    }
}
