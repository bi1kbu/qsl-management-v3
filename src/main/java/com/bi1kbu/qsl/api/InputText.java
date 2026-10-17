package com.bi1kbu.qsl.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class InputText {
    private InputText() {
    }

    public static String required(String value, String label, int maxLength) {
        String text = optional(value, label, maxLength);
        if (text == null) {
            throw invalid(label + "不能为空");
        }
        return text;
    }

    public static String optional(String value, String label, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.strip();
        if (text.length() > maxLength) {
            throw invalid(label + "超过 " + maxLength + " 个字符");
        }
        return text;
    }

    public static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
