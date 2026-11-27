package com.bi1kbu.qsl.adif;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** QSO field names and data types transcribed from the cached official ADIF 3.1.8 field table. */
public final class AdifFieldCatalog {
    private static final String FIELDS = """
        ADDRESS|MultilineString
        ADDRESS_INTL|IntlMultilineString
        AGE|Number
        ALTITUDE|Number
        ANT_AZ|Number
        ANT_EL|Number
        ANT_PATH|Enumeration
        ARRL_SECT|Enumeration
        AWARD_SUBMITTED|SponsoredAwardList
        AWARD_GRANTED|SponsoredAwardList
        A_INDEX|Number
        BAND|Enumeration
        BAND_RX|Enumeration
        CALL|String
        CHECK|String
        CLASS|String
        CLUBLOG_QSO_UPLOAD_DATE|Date
        CLUBLOG_QSO_UPLOAD_STATUS|Enumeration
        CNTY|Enumeration
        CNTY_ALT|Secondary Administrative SubdivisionListAlt
        COMMENT|String
        COMMENT_INTL|IntlString
        CONT|Enumeration
        CONTACTED_OP|String
        CONTEST_ID|String
        COUNTRY|String
        COUNTRY_INTL|IntlString
        CQZ|PositiveInteger
        CREDIT_SUBMITTED|CreditList
        CREDIT_GRANTED|CreditList
        DARC_DOK|Enumeration
        DCL_QSLRDATE|Date
        DCL_QSLSDATE|Date
        DCL_QSL_RCVD|Enumeration
        DCL_QSL_SENT|Enumeration
        DISTANCE|Number
        DXCC|Enumeration
        EMAIL|String
        EQ_CALL|String
        EQSL_AG|Enumeration
        EQSL_QSLRDATE|Date
        EQSL_QSLSDATE|Date
        EQSL_QSL_RCVD|Enumeration
        EQSL_QSL_SENT|Enumeration
        FISTS|PositiveInteger
        FISTS_CC|PositiveInteger
        FORCE_INIT|Boolean
        FREQ|Number
        FREQ_RX|Number
        GRIDSQUARE|GridSquare
        GRIDSQUARE_EXT|GridSquareExt
        GUEST_OP|String
        HAMLOGEU_QSO_UPLOAD_DATE|Date
        HAMLOGEU_QSO_UPLOAD_STATUS|Enumeration
        HAMQTH_QSO_UPLOAD_DATE|Date
        HAMQTH_QSO_UPLOAD_STATUS|Enumeration
        HRDLOG_QSO_UPLOAD_DATE|Date
        HRDLOG_QSO_UPLOAD_STATUS|Enumeration
        IOTA|IOTARefNo
        IOTA_ISLAND_ID|PositiveInteger
        ITUZ|PositiveInteger
        K_INDEX|Integer
        LAT|Location
        LON|Location
        LOTW_QSLRDATE|Date
        LOTW_QSLSDATE|Date
        LOTW_QSL_RCVD|Enumeration
        LOTW_QSL_SENT|Enumeration
        MAX_BURSTS|Number
        MODE|Enumeration
        MORSE_KEY_INFO|String
        MORSE_KEY_TYPE|Enumeration
        MS_SHOWER|String
        MY_ALTITUDE|Number
        MY_ANTENNA|String
        MY_ANTENNA_INTL|IntlString
        MY_ARRL_SECT|Enumeration
        MY_CITY|String
        MY_CITY_INTL|IntlString
        MY_CNTY|Enumeration
        MY_CNTY_ALT|Secondary Administrative SubdivisionListAlt
        MY_COUNTRY|String
        MY_COUNTRY_INTL|IntlString
        MY_CQ_ZONE|PositiveInteger
        MY_DARC_DOK|Enumeration
        MY_DXCC|Enumeration
        MY_FISTS|PositiveInteger
        MY_GRIDSQUARE|GridSquare
        MY_GRIDSQUARE_EXT|GridSquareExt
        MY_IOTA|IOTARefNo
        MY_IOTA_ISLAND_ID|PositiveInteger
        MY_ITU_ZONE|PositiveInteger
        MY_LAT|Location
        MY_LON|Location
        MY_MORSE_KEY_INFO|String
        MY_MORSE_KEY_TYPE|Enumeration
        MY_NAME|String
        MY_NAME_INTL|IntlString
        MY_POSTAL_CODE|String
        MY_POSTAL_CODE_INTL|IntlString
        MY_POTA_REF|POTARefList
        MY_RIG|String
        MY_RIG_INTL|IntlString
        MY_SIG|String
        MY_SIG_INTL|IntlString
        MY_SIG_INFO|String
        MY_SIG_INFO_INTL|IntlString
        MY_SOTA_REF|SOTARef
        MY_STATE|Enumeration
        MY_STREET|String
        MY_STREET_INTL|IntlString
        MY_USACA_COUNTIES|SecondarySubdivisionList
        MY_VUCC_GRIDS|GridSquareList
        MY_WWFF_REF|WWFFRef
        NAME|String
        NAME_INTL|IntlString
        NOTES|MultilineString
        NOTES_INTL|IntlMultilineString
        NR_BURSTS|Integer
        NR_PINGS|Integer
        OPERATOR|String
        OWNER_CALLSIGN|String
        PFX|String
        POTA_REF|POTARefList
        PRECEDENCE|String
        PROP_MODE|Enumeration
        PUBLIC_KEY|String
        QRZCOM_QSO_DOWNLOAD_DATE|Date
        QRZCOM_QSO_DOWNLOAD_STATUS|Enumeration
        QRZCOM_QSO_UPLOAD_DATE|Date
        QRZCOM_QSO_UPLOAD_STATUS|Enumeration
        QSLMSG|MultilineString
        QSLMSG_INTL|IntlMultilineString
        QSLMSG_RCVD|MultilineString
        QSLRDATE|Date
        QSLSDATE|Date
        QSL_RCVD|Enumeration
        QSL_RCVD_VIA|Enumeration
        QSL_SENT|Enumeration
        QSL_SENT_VIA|Enumeration
        QSL_VIA|String
        QSO_COMPLETE|Enumeration
        QSO_DATE|Date
        QSO_DATE_OFF|Date
        QSO_RANDOM|Boolean
        QTH|String
        QTH_INTL|IntlString
        REGION|Enumeration
        RIG|MultilineString
        RIG_INTL|IntlMultilineString
        RST_RCVD|String
        RST_SENT|String
        RX_PWR|Number
        SAT_MODE|String
        SAT_NAME|String
        SFI|Integer
        SIG|String
        SIG_INTL|IntlString
        SIG_INFO|String
        SIG_INFO_INTL|IntlString
        SILENT_KEY|Boolean
        SKCC|String
        SOTA_REF|SOTARef
        SRX|Integer
        SRX_STRING|String
        STATE|Enumeration
        STATION_CALLSIGN|String
        STX|Integer
        STX_STRING|String
        SUBMODE|String
        SWL|Boolean
        TEN_TEN|PositiveInteger
        TIME_OFF|Time
        TIME_ON|Time
        TX_PWR|Number
        UKSMG|PositiveInteger
        USACA_COUNTIES|SecondarySubdivisionList
        VE_PROV|String
        VUCC_GRIDS|GridSquareList
        WEB|String
        WWFF_REF|WWFFRef
        """;

    private static final Map<String, FieldType> BY_NAME = Arrays.stream(FIELDS.split("\\R"))
            .map(String::strip).filter(row -> !row.isEmpty()).map(row -> row.split("\\|", 2))
            .collect(Collectors.toUnmodifiableMap(parts -> parts[0], parts -> new FieldType(parts[1])));
    private static final Map<String, String> DATA_TYPES = BY_NAME.entrySet().stream()
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> entry.getValue().name()));

    private AdifFieldCatalog() {}

    static FieldType find(String name) {
        return BY_NAME.get(name);
    }

    public static Map<String, String> dataTypes() {
        return DATA_TYPES;
    }

    record FieldType(String name) {
        String indicator() {
            return switch (name) {
                case "Boolean" -> "B";
                case "Date" -> "D";
                case "Enumeration" -> "E";
                case "Number", "Integer", "PositiveInteger" -> "N";
                case "String" -> "S";
                case "IntlString" -> "I";
                case "MultilineString" -> "M";
                case "IntlMultilineString" -> "G";
                case "Time" -> "T";
                case "Location" -> "L";
                case "GridSquare", "GridSquareExt", "IOTARefNo", "CreditList", "SponsoredAwardList",
                        "POTARefList", "SOTARef", "WWFFRef", "GridSquareList", "SecondarySubdivisionList",
                        "Secondary Administrative SubdivisionListAlt" -> "S";
                default -> null;
            };
        }
    }
}
