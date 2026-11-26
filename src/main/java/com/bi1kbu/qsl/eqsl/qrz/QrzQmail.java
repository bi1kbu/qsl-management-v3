package com.bi1kbu.qsl.eqsl.qrz;

import java.util.Optional;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;

/** Reads the fixed qmail literal from a verified QRZ profile without evaluating its scripts. */
final class QrzQmail {
    private static final Pattern DECLARATION = Pattern.compile("(?m)(?:^|;)\\h*var\\h+qmail\\h*=\\h*");
    private static final Pattern LITERAL = Pattern.compile(
        "(?m)(?:'([^'\\r\\n\\\\]{1,600})'|\"([^\"\\r\\n\\\\]{1,600})\")\\h*(?=;|$)");
    private static final Pattern LENGTH = Pattern.compile("[0-9]{1,3}");

    private QrzQmail() { }

    static Optional<String> decode(String html) {
        String encoded = null;
        for (var script : Jsoup.parse(html).select("script:not([src])")) {
            if (script.closest("#t_bio, #bio") != null) {
                continue;
            }
            String code = script.data();
            var declaration = DECLARATION.matcher(code);
            if (!declaration.find()) {
                continue;
            }
            var literal = LITERAL.matcher(code).region(declaration.end(), code.length());
            if (encoded != null || !literal.lookingAt() || declaration.find()) {
                return Optional.empty();
            }
            encoded = literal.group(1) == null ? literal.group(2) : literal.group(1);
        }
        if (encoded == null) {
            return Optional.empty();
        }

        // QRZ stores the decimal length backwards and interleaves the reversed address with filler.
        int separator = encoded.lastIndexOf('!');
        if (separator < 1 || !LENGTH.matcher(encoded.substring(separator + 1)).matches()) {
            return Optional.empty();
        }
        int length = Integer.parseInt(new StringBuilder(encoded.substring(separator + 1)).reverse().toString());
        if (length < 1 || length > 254 || separator < 2 * length - 1) {
            return Optional.empty();
        }
        var decoded = new StringBuilder(length);
        for (int index = separator - 1; decoded.length() < length; index -= 2) {
            decoded.append(encoded.charAt(index));
        }
        try {
            return Optional.of(QrzEmailParsing.mailbox(decoded.toString()));
        } catch (QrzEmailParseException invalidMailbox) {
            return Optional.empty();
        }
    }
}
