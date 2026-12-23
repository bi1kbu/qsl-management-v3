package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.card.CardDesign.Side;

/** 新请求提交两面完整设置。旧客户端只有显示图，不能覆盖另一面及选面。 */
record DesignImageSelection(String front, String back, Side displaySide, Side printSide) {
    static DesignImageSelection of(CardDesign before, String legacy, String front, String back,
                                   String displaySide, String printSide) {
        var display = before == null ? Side.FRONT : before.getDisplaySide();
        var print = before == null ? Side.BACK : before.getPrintSide();
        if (front == null && back == null && displaySide == null && printSide == null) {
            String image = InputText.optional(legacy, "图片附件编号", 253);
            if (before == null || before.getBackImage() == null && display == Side.FRONT && print == Side.BACK) {
                return new DesignImageSelection(image, null, display, print);
            }
            String previousFront = before.getImage() == null ? null : before.getImage().attachmentName();
            String previousBack = before.getBackImage() == null ? null : before.getBackImage().attachmentName();
            return new DesignImageSelection(image != null && display == Side.FRONT ? image : previousFront,
                image != null && display == Side.BACK ? image : previousBack, display, print);
        }
        return new DesignImageSelection(InputText.optional(front, "正面图片附件编号", 253),
            InputText.optional(back, "反面图片附件编号", 253),
            side(displaySide, display), side(printSide, print));
    }

    private static Side side(String value, Side fallback) {
        if (value == null) { return fallback; }
        try {
            return Side.valueOf(value);
        } catch (IllegalArgumentException error) {
            throw InputText.invalid("卡款显示面和打印面只能为 FRONT 或 BACK");
        }
    }
}
