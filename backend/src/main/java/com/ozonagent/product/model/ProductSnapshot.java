package com.ozonagent.product.model;

import java.util.List;

/**
 * 素材准备所需的商品摘要和页面图片。
 *
 * @param product 商品及其有明确归属的规格图
 * @param pageImages 商品图及详情图，归属需要后续核对
 */
public record ProductSnapshot(
        Product product,
        List<ProductImageSource> pageImages
) {
}
