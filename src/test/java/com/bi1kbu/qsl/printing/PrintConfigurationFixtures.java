package com.bi1kbu.qsl.printing;

public final class PrintConfigurationFixtures {
    private PrintConfigurationFixtures() { }

    public static PrintDocument template() {
        return PrintDocument.template(PrintUpload.parseJson("""
            {"format":"qsl-print-template","version":1,"id":"local","name":"3 号信封","unit":"mm",
             "page":{"width":175,"height":125},"fields":[],"assets":{},"background":null,"elements":[]}
            """));
    }

    public static PrintDocument calibration() {
        return PrintDocument.calibration(PrintUpload.parseJson("""
            {"format":"qsl-print-printer-profile","version":1,"backend":"qt-native",
             "printer":{"queueName":"private-queue","portName":"private-port","driverName":"Test Printer"},
             "name":"private-name","id":"private-id",
             "media":{"widthMm":175,"heightMm":125,"orientation":"landscape","paperSource":"driver-default",
                      "feedMode":"manual-single","insertionNote":"private-note"},
             "driverSnapshot":{"dpiX":300,"dpiY":300,"printableCommandRectMm":null},
             "calibration":{"model":"translation","correctionMm":{"x":0.25,"y":-0.2},"safetyInsetMm":0.5,
                "measuredPaperRectMm":{"x":4,"y":4,"width":167,"height":117},
                "validatedAt":"2026-12-23T01:15:00Z"}}
            """), null);
    }
}
