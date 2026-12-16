package com.bi1kbu.qsl.eqsl.qrz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class QrzHtmlProfileExtractorTest {
    private final QrzHtmlProfileExtractor extractor = new QrzHtmlProfileExtractor();

    @Test
    void keepsFormalAddressLinesIncludingAttentionAndDoesNotGuessPostalParts() {
        var result = extract("""
            <div id="csdata"><span class="hamcall">AA1AA</span>
              <span class="cland"><span onclick="window.location='/atlas?dxcc=291'">DXCC Country</span></span>
              <p class="m0" style="color: #666; font-weight: normal; font-size: 17px">Example Trustee<br>
                <span style="color: black; font-weight: bold">Example Radio Club</span><span class="csgnl none">, AA1AA</span>
                <br/>10 Example Street<br/>Example City, ST 00123<br/>Mailing Country</p>
              <p class="mt05 f9"><b>QSL:</b> Direct with return postage.</p>
              <p class="m0 f8">Page managed by BB2BB Lookups: 123</p>
            </div>
            <div id="t_bio"><p>Another person's name and mailing address.</p></div>
            <div id="t_detail"><table id="dt">
              <tr><td class="dh">QSL Info</td><td class="dw">Direct with return postage.</td></tr>
              <tr><td class="dh">QSL by Mail?</td><td class="dw">Yes <span>(Will this ham QSL by Postal Mail?)</span></td></tr>
              <tr><td class="dh">Grid Square</td><td class="di">AA00aa</td></tr>
            </table></div>
            <footer>Unrelated mailing address.</footer><script>privateRuntimeToken='do-not-return';</script>
            """);

        assertThat(result.recipient()).isEqualTo("Example Radio Club");
        assertThat(result.address()).isEqualTo("Example Trustee\n10 Example Street\nExample City, ST 00123\nMailing Country");
        assertThat(result.country()).isNull();
        assertThat(result.postalCode()).isNull();
        assertThat(result.phone()).isNull();
        assertThat(result.instructions()).isEqualTo("QSL Info: Direct with return postage.\nQSL by Mail?: Yes (Will this ham QSL by Postal Mail?)");
        assertThat(result.source()).isEqualTo("https://www.qrz.com/db/AA1AA");
        assertThat(result.rawText()).contains("Example Trustee", "Example Radio Club", "Mailing Country", "Grid Square: AA00aa")
            .doesNotContain("DXCC Country", "AA1AA", "Page managed", "Another person's", "Unrelated", "privateRuntimeToken");
    }

    @Test
    void retainsChineseAndNestedNameTextWithoutTransliterationOrInventingMissingValues() {
        var result = extract("""
            <div id="csdata"><span class="hamcall">AA1AA</span>
            <p class="m0" style="FONT-SIZE : 17px"><span style="FONT-WEIGHT: bold">测试<span style="font-weight:bold">电台</span></span>
            <br/>示例省示例市<br/>第八号邮政信箱</p></div>
            """);

        assertThat(result.recipient()).isEqualTo("测试电台");
        assertThat(result.address()).isEqualTo("示例省示例市\n第八号邮政信箱");
        assertThat(result.country()).isNull();
        assertThat(result.instructions()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<p class='m0' style='font-size:17px'><span style='font-weight:bold'>Example Operator</span></p>",
        "<p class='m0' style='font-size:17px'><span style='font-weight:bold'>Example Operator</span><br/><span hidden>Hidden address</span></p>"})
    void nameOnlyProfileDoesNotInventAnAddress(String block) {
        var result = extract("<div id='csdata'><span class='hamcall'>AA1AA</span>" + block + "</div>");
        assertThat(result.recipient()).isEqualTo("Example Operator");
        assertThat(result.address()).isNull();
    }

    @Test
    void unknownAddressLayoutKeepsSourceTextForReviewInsteadOfGuessingFields() {
        var result = extract("""
            <div id="csdata"><span class="hamcall">AA1AA</span>
              <address>Example Operator<br/>10 Example Street</address>
              <p><b>QSL:</b> Bureau only.</p>
            </div>
            """);

        assertThat(result.recipient()).isNull();
        assertThat(result.address()).isNull();
        assertThat(result.rawText()).contains("Example Operator", "10 Example Street");
        assertThat(result.instructions()).isEqualTo("QSL: Bureau only.");
        assertThat(result.notices()).anySatisfy(notice -> assertThat(notice).contains("未识别"));
    }

    @Test
    void ambiguousAddressBlocksAreNotSilentlyMerged() {
        String block = "<p class='m0' style='font-size:17px'><span style='font-weight:bold'>%s</span><br/>%s</p>";
        var result = extract("<div id='csdata'><span class='hamcall'>AA1AA</span>"
            + block.formatted("First Operator", "First Street") + block.formatted("Second Operator", "Second Street") + "</div>");

        assertThat(result.recipient()).isNull();
        assertThat(result.address()).isNull();
        assertThat(result.rawText()).contains("First Operator", "First Street", "Second Operator", "Second Street");
        assertThat(result.notices()).anySatisfy(notice -> assertThat(notice).contains("多个"));
    }

    @Test
    void multipleNamesRemainInAddressEvidenceUntilReviewed() {
        var result = extract("""
            <div id="csdata"><span class="hamcall">AA1AA</span>
            <p class="m0" style="font-size:17px"><span style="font-weight:bold">First Operator</span><br/>
            <span style="font-weight:bold">Second Operator</span><br/>10 Example Street</p></div>
            """);

        assertThat(result.recipient()).isNull();
        assertThat(result.address()).isEqualTo("First Operator\nSecond Operator\n10 Example Street");
        assertThat(result.notices()).anySatisfy(notice -> assertThat(notice).contains("未能唯一识别"));
    }

    @Test
    void profileSourceEncodesCallsignAsOnePathSegment() {
        var document = QrzHtmlEmailExtractor.checkedDocument("<html><body><div id='csdata'>Example Operator</div></body></html>");
        assertThat(extractor.extract("AA1AA/P", document).source()).isEqualTo("https://www.qrz.com/db/AA1AA%2FP");
    }

    @Test
    void excessiveReviewEvidenceFailsExplicitlyRatherThanSilentlyTruncatingTheAddress() {
        assertThatThrownBy(() -> extract("<div id='csdata'>" + "x".repeat(16_001) + "</div>"))
            .isInstanceOfSatisfying(QrzEmailParseException.class,
                error -> assertThat(error.reason()).isEqualTo(QrzEmailParseException.Reason.RESOURCE_LIMIT));
    }

    private QrzProfileDetails extract(String body) {
        return extractor.extract("AA1AA", QrzHtmlEmailExtractor.checkedDocument("<html><body>" + body + "</body></html>"));
    }
}
