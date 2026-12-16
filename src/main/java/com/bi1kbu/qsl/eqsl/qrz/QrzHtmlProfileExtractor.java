package com.bi1kbu.qsl.eqsl.qrz;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.web.util.UriComponentsBuilder;

/** Reads the formal profile block from an already bounded, access-checked and identified QRZ document. */
final class QrzHtmlProfileExtractor {
    private static final Pattern ADDRESS_STYLE = Pattern.compile(
        "(?:^|;)\\s*font-size\\s*:\\s*17px\\s*(?:!important\\s*)?(?:;|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME_STYLE = Pattern.compile(
        "(?:^|;)\\s*font-weight\\s*:\\s*bold\\s*(?:!important\\s*)?(?:;|$)", Pattern.CASE_INSENSITIVE);
    private static final int MAX_REVIEW_CHARS = 16_000;

    QrzProfileDetails extract(String callsign, Document checkedDocument) {
        var document = checkedDocument.clone();
        // This QRZ-only duplicate callsign is hidden by the site's stylesheet, not an inline style.
        document.select("#csdata .csgnl.none").remove();
        var notices = new ArrayList<String>();
        var blocks = document.select("#csdata > p.m0").stream()
            .filter(block -> ADDRESS_STYLE.matcher(block.attr("style")).find()).toList();
        String recipient = null;
        String address = null;
        if (blocks.size() == 1) {
            Element block = blocks.getFirst().clone();
            var names = block.select("span[style]").stream()
                .filter(QrzHtmlProfileExtractor::name)
                .filter(candidate -> candidate.parents().stream().noneMatch(parent -> parent != block && name(parent)))
                .toList();
            if (names.size() == 1) {
                recipient = text(names.getFirst());
                names.getFirst().remove();
            } else {
                notices.add("未能唯一识别 QRZ 正式收件名称，请根据资料原文核对。");
            }
            address = text(block);
        } else {
            notices.add(blocks.isEmpty() ? "未识别到 QRZ 正式通信地址，请根据资料原文核对。"
                : "QRZ 页面出现多个通信地址区域，请根据资料原文核对。");
        }

        var rows = detailRows(document);
        var instructions = new LinkedHashSet<String>();
        for (var row : rows) {
            if (row.label().equals("QSL Info") || row.label().equals("QSL by Mail?")) {
                instructions.add(row.label() + ": " + row.value());
            }
        }
        if (rows.stream().noneMatch(row -> row.label().equals("QSL Info"))) {
            for (var paragraph : document.select("#csdata > p")) {
                var labels = paragraph.children().stream().filter(child -> child.normalName().equals("b")
                    && child.text().strip().equals("QSL:")).toList();
                if (labels.size() == 1) { instructions.add(text(paragraph)); }
            }
        }
        var raw = new ArrayList<String>();
        var summary = document.selectFirst("#csdata");
        if (summary != null) {
            // Keep formal source text for correction, without flags, counters, email hover controls or scripts.
            summary = summary.clone();
            summary.select(".hamcall, .cland, #qem, input, button, iframe").remove();
            summary.select("p.m0.f8").remove();
            String value = text(summary);
            if (value != null) { raw.add(value); }
        }
        for (var row : rows) { raw.add(row.label() + ": " + row.value()); }
        String rawText = nullable(String.join("\n", raw));
        if (rawText != null && rawText.length() > MAX_REVIEW_CHARS) {
            throw new QrzEmailParseException(QrzEmailParseException.Reason.RESOURCE_LIMIT);
        }
        // The formal address is line-based: its city, postal code and country are not labeled separately.
        // Retain all lines (including attention text) and leave splitting to the person reviewing this address.
        if (address != null) { notices.add("地址保留网页原文；请核对收件名称、国家／地区、邮编、电话及收卡说明后保存。"); }
        String source = UriComponentsBuilder.fromUriString("https://www.qrz.com").pathSegment("db", callsign)
            .build().encode().toUriString();
        return new QrzProfileDetails(recipient, null, address, null, null,
            nullable(String.join("\n", instructions)), source, rawText, notices);
    }

    private static List<DetailRow> detailRows(Document document) {
        var result = new ArrayList<DetailRow>();
        for (var row : document.select("#t_detail #dt tr")) {
            var cells = row.children();
            if (cells.size() != 2 || !cells.getFirst().hasClass("dh")
                || !(cells.get(1).hasClass("di") || cells.get(1).hasClass("dw"))) { continue; }
            String label = text(cells.getFirst());
            String value = text(cells.get(1));
            if (label != null && value != null) { result.add(new DetailRow(label, value)); }
        }
        return result;
    }

    private static boolean name(Element element) {
        return element.normalName().equals("span") && NAME_STYLE.matcher(element.attr("style")).find();
    }

    private static String text(Element element) {
        return nullable(element.wholeText().replace('\u00a0', ' ').lines().map(String::strip)
            .filter(line -> !line.isEmpty()).reduce((left, right) -> left + "\n" + right).orElse(""));
    }

    private static String nullable(String value) { return value.isBlank() ? null : value; }
    private record DetailRow(String label, String value) { }
}
