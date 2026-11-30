package com.ozonagent.product.model;

import java.util.List;

/**
 * 用于选款的商品摘要。
 *
 * @param offerId 1688 商品 ID
 * @param productName 采集页商品标题
 * @param sourceUrl 商品详情页链接，缺失或无效时为空
 * @param skus 按采集顺序排列的可选规格
 */
public record Product(
        String offerId,
        String productName,
        String sourceUrl,
        List<Sku> skus
) {
}

