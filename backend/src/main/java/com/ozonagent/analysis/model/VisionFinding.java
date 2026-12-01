package com.ozonagent.analysis.model;

/**
 * 绑定到当前素材包编号的图片观察，供规格核对。
 *
 * @param assetId 当前素材包内的图片 ID
 * @param observation 来自该图片内容的观察
 */
public record VisionFinding(
        String assetId,
        ImageObservation observation
) {
}
