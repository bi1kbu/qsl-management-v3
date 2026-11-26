package com.bi1kbu.qsl.eqsl.qrz;

import java.util.List;

/** Extraction evidence, never a selected recipient or proof of mailbox ownership/deliverability. */
public record QrzEmailCandidates(Source source, List<Candidate> candidates, List<String> notices) {
    public QrzEmailCandidates {
        candidates = List.copyOf(candidates);
        notices = List.copyOf(notices);
    }

    public Outcome outcome() {
        return candidates.isEmpty() ? Outcome.NO_EMAIL_IN_CONTENT : Outcome.CANDIDATES_FOUND;
    }

    public enum Source { OFFICIAL_XML, PROVIDED_HTML }

    public enum Outcome { CANDIDATES_FOUND, NO_EMAIL_IN_CONTENT }

    public enum Location { XML_EMAIL_FIELD, HTML_MAILTO, HTML_VISIBLE_TEXT, HTML_QRZ_QMAIL }

    public record Candidate(String address, List<Evidence> evidence) {
        public Candidate {
            evidence = List.copyOf(evidence);
        }
    }

    /** Plain text only. Excerpts preserve source text; surrounding content may be omitted. */
    public record Evidence(Location location, String section, String originalValue, String context) { }
}
