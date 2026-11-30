package com.ozonagent.product.model;

/**
 * 单个规格的工作台预览信息。
 *
 * @param skuId 选款使用的唯一标识
 * @param name 显示给用户的规格名称
 * @param imageUrl 该规格的原图链接，缺失或无效时为空
 * @param thumbnailUrl 采集到的 CDN 缩略图，存在对应原图候选时保留以供列表预览和回退
 */
public record Sku(
        String skuId,
        String name,
        String imageUrl,
        String thumbnailUrl
) {
}

