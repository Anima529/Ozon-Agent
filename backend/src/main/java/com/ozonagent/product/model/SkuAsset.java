package com.ozonagent.product.model;

/**
 * 本地图片的来源记录与可复核属性。
 *
 * @param offerId 商品 ID
 * @param skuId 采集器标注的所属规格，页面候选图片尚未确认归属时为 null
 * @param sourceField 原始采集文件中的字段位置
 * @param collectedUrl 插件实际采集的地址
 * @param sourceUrl 下载成功的地址
 * @param width 图片宽度，单位为像素
 * @param height 图片高度，单位为像素
 * @param contentType 根据图片内容识别的媒体类型
 * @param sha256 原始图片字节的 SHA-256 摘要
 */
public record SkuAsset(
        String offerId,
        String skuId,
        String sourceField,
        String collectedUrl,
        String sourceUrl,
        int width,
        int height,
        String contentType,
        String sha256
) {
}
