package com.ozonagent.planning.model;

/** 套图中未安排的图型及其取舍依据。 */
public record OmittedImageType(
        String type, // 未安排也未合并进其他图片的表达目标
        String reason // 缺少的证据或素材，或与其他图片的表达重叠
) {
}
