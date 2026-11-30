package com.ozonagent.product.model;

/**
 * 从采集快照定位图片的地址及证据位置。
 *
 * @param field 原始 JSON 路径，例如 detailImages[0]
 * @param collectedUrl 插件记录的地址
 * @param downloadUrl 还原已知缩略图格式后的候选原图地址，无效地址为 null
 */
public record ProductImageSource(
        String field,
        String collectedUrl,
        String downloadUrl
) {
}
