package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.cabrillo.CabrilloLayout;
import com.bi1kbu.qsl.cabrillo.CabrilloParser;

/** The selected file syntax and layout are fixed when source rows are uploaded. */
public enum ImportFormat {
    ADI, ADI_UTF8, ADX, CABRILLO_RST, CABRILLO_GRID;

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
        };
    }

    public boolean cabrillo() {
        return this == CABRILLO_RST || this == CABRILLO_GRID;
    }
}
