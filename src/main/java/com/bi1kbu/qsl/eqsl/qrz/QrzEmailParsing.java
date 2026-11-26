package com.bi1kbu.qsl.eqsl.qrz;

import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.INVALID_RESPONSE;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.RESOURCE_LIMIT;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class QrzEmailParsing {
    static final int MAX_CANDIDATES = 128;
    static final int MAX_EVIDENCE = 512;
    static final int MAX_CONTEXT_CHARS = 1000;
    private final Map<String, String> addresses = new LinkedHashMap<>();
    private final Map<String, Set<QrzEmailCandidates.Evidence>> evidence = new LinkedHashMap<>();
    private int evidenceCount;

    static void input(String content, int maxLength) {
        if (content == null || content.isBlank()) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        if (content.length() > maxLength) {
            throw new QrzEmailParseException(RESOURCE_LIMIT);
        }
    }

    static String mailbox(String value) {
        String address = value.strip();
        if (address.isEmpty() || address.length() > 254
            || address.chars().anyMatch(character -> character < 32 || character == 127)) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        try {
            var parsed = InternetAddress.parse(address, true);
            if (parsed.length != 1 || parsed[0].isGroup() || parsed[0].getPersonal() != null
                || !address.equals(parsed[0].getAddress())) {
                throw new QrzEmailParseException(INVALID_RESPONSE);
            }
            parsed[0].validate();
        } catch (AddressException error) {
            // AddressException contains the rejected input. Keep it out of diagnostic exceptions.
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        return address;
    }

    void add(String address, QrzEmailCandidates.Evidence occurrence) {
        int separator = address.lastIndexOf('@');
        // Domain case is immaterial, but local-part case can distinguish different mailboxes.
        String key = address.substring(0, separator) + address.substring(separator).toLowerCase(Locale.ROOT);
        if (!addresses.containsKey(key) && addresses.size() >= MAX_CANDIDATES) {
            throw new QrzEmailParseException(RESOURCE_LIMIT);
        }
        addresses.putIfAbsent(key, address);
        if (evidence.computeIfAbsent(key, unused -> new LinkedHashSet<>()).add(occurrence)
            && ++evidenceCount > MAX_EVIDENCE) {
            throw new QrzEmailParseException(RESOURCE_LIMIT);
        }
    }

    QrzEmailCandidates result(QrzEmailCandidates.Source source) {
        return result(source, List.of());
    }

    QrzEmailCandidates result(QrzEmailCandidates.Source source, List<String> notices) {
        List<QrzEmailCandidates.Candidate> candidates = new ArrayList<>();
        addresses.forEach((key, value) -> candidates.add(
            new QrzEmailCandidates.Candidate(value, List.copyOf(evidence.get(key)))));
        return new QrzEmailCandidates(source, candidates, notices);
    }

    static String excerpt(String text, int occurrence) {
        int start = Math.max(0, occurrence - MAX_CONTEXT_CHARS / 2);
        int end = Math.min(text.length(), start + MAX_CONTEXT_CHARS);
        return text.substring(start, end);
    }
}
