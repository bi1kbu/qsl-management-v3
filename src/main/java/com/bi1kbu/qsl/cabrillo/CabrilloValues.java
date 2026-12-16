package com.bi1kbu.qsl.cabrillo;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;

/** Cabrillo wire values, shared by parsing and serialization. */
public final class CabrilloValues {
    public static final int MAX_EXCHANGE_LENGTH = 64;
    public static final int MAX_CALLSIGN_LENGTH = 20;
    static final Set<String> MODES = Set.of("CW", "PH", "FM", "RY", "DG");
    // WWROF Cabrillo QSO data specification; these are band codes, not exact frequencies.
    public static final Map<String, String> BANDS = Map.ofEntries(
            Map.entry("1800", "160m"), Map.entry("3500", "80m"), Map.entry("7000", "40m"),
            Map.entry("14000", "20m"), Map.entry("21000", "15m"), Map.entry("28000", "10m"),
            Map.entry("50", "6m"), Map.entry("70", "4m"), Map.entry("144", "2m"),
            Map.entry("222", "1.25m"), Map.entry("432", "70cm"), Map.entry("902", "33cm"),
            Map.entry("1.2G", "23cm"), Map.entry("2.3G", "13cm"), Map.entry("3.4G", "9cm"),
            Map.entry("5.7G", "6cm"), Map.entry("10G", "3cm"), Map.entry("24G", "1.25cm"),
            Map.entry("47G", "6mm"), Map.entry("75G", "4mm"), Map.entry("122G", "2.5mm"),
            Map.entry("134G", "2mm"), Map.entry("241G", "1mm"), Map.entry("LIGHT", "submm"));

    private CabrilloValues() { }

    public static boolean frequency(String value) {
        if (value == null) return false;
        if (BANDS.containsKey(value)) return true;
        if (!value.matches("[0-9]{1,5}")) return false;
        int khz = Integer.parseInt(value);
        return khz > 0 && khz < 50000;
    }

    static boolean date(String value) {
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return false;
        try {
            return LocalDate.parse(value).getYear() > 0;
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    static boolean time(String value) {
        return value.matches("(?:[01][0-9]|2[0-3])[0-5][0-9]");
    }

    public static boolean contest(String value) {
        return value != null && value.matches("[A-Z0-9-]{1,32}");
    }

    public static boolean callsign(String value) {
        return value != null && value.length() <= MAX_CALLSIGN_LENGTH
                && value.matches("[A-Z0-9]+(?:/[A-Z0-9]+)*");
    }

    public static boolean rst(String value) {
        return value != null && value.matches("[1-5][1-9][1-9]?");
    }

    public static boolean exchange(String value) {
        return value != null && value.length() <= MAX_EXCHANGE_LENGTH && token(value);
    }

    public static boolean grid(String value) {
        return value != null && value.matches("[A-R]{2}[0-9]{2}(?:[A-X]{2}(?:[0-9]{2}(?:[A-X]{2}(?:[0-9]{2})?)?)?)?");
    }

    static boolean printable(String value) {
        return value.chars().allMatch(character -> character >= 0x20 && character <= 0x7e);
    }

    static boolean token(String value) {
        return !value.isEmpty() && printable(value) && value.indexOf(' ') < 0;
    }
}
