package com.ozonagent.planning.model;

/** 套图中未安排的图型及其取舍依据。 */
public record OmittedImageType(
        PlanImageType type, // 未纳入该 SKU 计划的图型
        String reason // 缺少的证据或素材，或与其他图片的表达重叠
) {
}
