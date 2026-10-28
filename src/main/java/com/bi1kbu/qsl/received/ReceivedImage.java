package com.bi1kbu.qsl.received;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.annotation.JsonDeserialize;

/** Filename is Halo's display name at selection, not the original upload filename. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ReceivedImage(String attachmentName, String path, String fileName, Side side,
                            @Schema(nullable = true) String purpose) {
    @JsonDeserialize(using = ReceivedImageSideInput.class)
    public enum Side { FRONT, BACK, OTHER }
}
