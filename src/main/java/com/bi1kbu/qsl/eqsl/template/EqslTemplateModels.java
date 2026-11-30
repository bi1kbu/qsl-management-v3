package com.bi1kbu.qsl.eqsl.template;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.eqsl.render.EqslFonts;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.Alignment;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.BackgroundFit;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.VerticalAlignment;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class EqslTemplateModels {
    private EqslTemplateModels() { }

    public record Layout(@JsonDeserialize(using = IntegerInput.class) Long width,
                         @JsonDeserialize(using = IntegerInput.class) Long height,
                         BackgroundFit backgroundFit, List<Element> elements) { }

    public record Element(String id, String content,
                          @JsonDeserialize(using = IntegerInput.class) Long x,
                          @JsonDeserialize(using = IntegerInput.class) Long y,
                          @JsonDeserialize(using = IntegerInput.class) Long width,
                          @JsonDeserialize(using = IntegerInput.class) Long height,
                          String fontId, Double fontSize, String color, Boolean bold, Boolean italic,
                          Alignment alignment,
                          // Absence is the historical TOP layout. Keep old snapshot JSON and digests unchanged.
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using = EqslVerticalAlignmentInput.class) VerticalAlignment verticalAlignment) { }

    public record Create(String requestId, String name, Boolean enabled, String imageAttachmentName, Layout layout) { }
    public record Update(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision,
                         String name, Boolean enabled, String imageAttachmentName, Layout layout) { }
    public record Preview(String templateId, String qsoId, String imageAttachmentName, Layout layout) { }
    public record Draft(String name, Boolean enabled,
                        @JsonProperty(value = "imageAttachmentName", required = true) String imageAttachmentName,
                        Layout layout) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ValidatedDraft(String name, boolean enabled, Layout layout, CardImageService.ImageView image,
                                 boolean imageIgnored) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String id, String callsignId, Long version, String businessRevision, String name,
                       boolean enabled, Layout layout, CardImageService.ImageView image,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt, boolean auditPending) {
        static View from(EqslTemplate template, CardImageService.ImageView image) {
            var spec = template.getSpec();
            return new View(template.getMetadata().getName(), spec.callsignId(), template.getMetadata().getVersion(),
                template.getBusinessRevision(), spec.name(), spec.enabled(), spec.layout(), image,
                spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(), template.getPendingAudit() != null);
        }
    }

    public record Templates(List<View> items, int page, int size, long total) { }
    public record Field(String id, String label, String unit) { }
    public record Limits(int maxDimension, long maxPixels, int maxTextBoxes, int maxTextLength,
                         int maxTotalTextLength, float maxFontSize) { }
    public record Options(List<EqslFonts.Option> fonts, List<Field> fields, Limits limits, boolean canPreview) { }
}
