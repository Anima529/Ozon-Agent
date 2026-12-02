package com.ozonagent.generation.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** 单张成图的布局调整。商品文案和数值仍来自计划。 */
public record ImageLayout(
        ImageCrop crop, // 可选的原图裁切范围
        List<MeasurementLine> measurements, // 尺寸图上经核对的测量线，可为空
        @JsonInclude(JsonInclude.Include.NON_NULL) LayoutPoint focus, // 功能图所指向的原图位置
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean redesign // 显式请求用已存底图重新排版
) {
    /**
     * 创建仅指定裁切或测量线的布局。
     *
     * @param crop 经核对的原图裁切范围
     * @param measurements 经核对的测量线
     */
    public ImageLayout(ImageCrop crop, List<MeasurementLine> measurements) {
        this(crop, measurements, null, null);
    }
}
