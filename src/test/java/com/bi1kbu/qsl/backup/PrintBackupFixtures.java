package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.printing.PrintConfiguration;
import com.bi1kbu.qsl.printing.PrintDocument;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;

/** Stored documents built independently of the upload parser, including the previous release's layout. */
final class PrintBackupFixtures {
    private static final ObjectMapper JSON = new ObjectMapper();

    private PrintBackupFixtures() { }

    static ObjectNode template() throws JsonProcessingException {
        return (ObjectNode) JSON.readTree("""
            {"format":"qsl-print-template","version":1,"id":"layout","name":"发射地址","unit":"mm",
             "page":{"width":125,"height":175,"printRotation":-90},
             "fields":[{"name":"发射地址","type":"string","systemKey":"qsos[0].stationLocation",
                        "qthPriority":["myGridsquare","myCity","myCityIntl"]},
                       {"name":"收件地址","type":"string","systemKey":"recipient.addressLine2"}],
             "assets":{},"background":null,
             "elements":[{"id":"a","type":"text","binding":"发射地址","x":5,"y":20,"width":110,"height":10,
                          "font":{"family":"Example","sizePt":14}},
                         {"id":"b","type":"text","binding":"收件地址","x":5,"y":40,"width":110,"height":10,
                          "font":{"family":"Example","sizePt":12}}],
             "elementOrder":["b","a"]}
            """);
    }

    static ObjectNode calibration(int version, int pages) throws JsonProcessingException {
        var root = (ObjectNode) JSON.readTree("""
            {"format":"qsl-print-printer-profile","version":1,"backend":"qt-native","printerModel":"Label",
             "media":{"widthMm":175.0,"heightMm":125.0,"orientation":"landscape",
                      "paperSource":"driver-default","feedMode":"manual-single"},
             "driverSnapshot":{"dpiX":300,"dpiY":300,"printableCommandRectMm":null,"effectivePaperSource":"Auto"},
             "calibration":{"model":"translation","correctionMm":{"x":0.25,"y":-0.2},"safetyInsetMm":0.5,
                 "measuredPaperRectMm":{"x":4,"y":4,"width":167,"height":117},
                 "validatedAt":"2026-12-23T01:15:00+08:00","verification":{"toleranceMm":0.5,"sheets":[]}}}
            """);
        if (version == 2) {
            root.put("version", 2);
            root.withObject("/media").put("paperSource", "Manual");
            root.withObject("/driverSnapshot").put("effectivePaperSource", "256");
            root.withObject("/calibration").put("model", "translation-scale-y").put("scaleY", 1.002);
        }
        var sheets = root.withArray("/calibration/verification/sheets");
        for (int i = 0; i < pages; i++) {
            var sheet = sheets.addArray();
            for (int[] point : new int[][]{{10, 10}, {160, 10}, {10, 110}}) {
                var mark = sheet.addObject();
                mark.putArray("targetMm").add(point[0]).add(point[1]);
                mark.putArray("actualMm").add(point[0]).add(point[1]);
                mark.putArray("residualMm").add(0).add(0);
            }
        }
        return root;
    }

    static PrintConfiguration record(String id, ObjectNode content) {
        var kind = content.has("page") ? PrintConfiguration.Kind.TEMPLATE : PrintConfiguration.Kind.CALIBRATION;
        var document = kind == PrintConfiguration.Kind.TEMPLATE
            ? new PrintDocument("发射地址", 1, null, 175, 125, null, null, null, content.toString())
            : new PrintDocument("Label 175 × 125 mm", content.get("version").intValue(), "Label", 175, 125,
                "landscape", content.at("/media/paperSource").textValue(), "manual-single", content.toString());
        var item = new PrintConfiguration();
        item.setMetadata(RequestIdentity.metadata(id));
        item.setSpec(new PrintConfiguration.Spec("instance", kind, document, false, "creator", Instant.EPOCH,
            "editor", Instant.EPOCH.plusSeconds(1)));
        item.setCreationDigest(RequestIdentity.digest(document.json()));
        return item;
    }
}
