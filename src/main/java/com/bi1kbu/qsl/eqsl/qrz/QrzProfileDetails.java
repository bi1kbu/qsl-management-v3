package com.bi1kbu.qsl.eqsl.qrz;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** QRZ profile evidence for human review; none of these fields is a confirmed mailing destination. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record QrzProfileDetails(String recipient, String country, String address, String postalCode,
                                String phone, String instructions, String source, String rawText,
                                List<String> notices) {
    public QrzProfileDetails {
        notices = List.copyOf(notices);
    }
}
