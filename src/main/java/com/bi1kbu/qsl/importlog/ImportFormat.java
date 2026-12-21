package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.cabrillo.CabrilloLayout;
import com.bi1kbu.qsl.cabrillo.CabrilloParser;

/** Structured batches arrive as confirmed rows, never through the file parser. */
public enum ImportFormat {
    ADI, ADI_UTF8, ADX, CABRILLO_RST, CABRILLO_GRID, STRUCTURED;

    public void requireFileFormat() {
        if (this == STRUCTURED) {
            throw InputText.invalid("结构化日志须由接入插件核对后提交");
        }
    }

    public AdifDocument parse(byte[] bytes) {
        return switch (this) {
            case CABRILLO_RST -> new CabrilloParser().parse(bytes, CabrilloLayout.RST_EXCHANGE);
            case CABRILLO_GRID -> new CabrilloParser().parse(bytes, CabrilloLayout.GRID);
            default -> new AdifParser().parse(bytes, mappingFormat());
        };
    }

    /** Cabrillo adapters emit ASCII ADIF fields for the shared fact mapper. */
    public AdifParser.Format mappingFormat() {
        return switch (this) {
            case ADI, CABRILLO_RST, CABRILLO_GRID -> AdifParser.Format.ADI;
            case ADI_UTF8 -> AdifParser.Format.ADI_UTF8;
            case ADX -> AdifParser.Format.ADX;
            case STRUCTURED -> throw InputText.invalid("结构化日志不使用 ADIF 字段解析");
        };
    }

    public boolean cabrillo() {
        return this == CABRILLO_RST || this == CABRILLO_GRID;
    }
}
