package com.ozonagent.product.model;

import java.util.List;

/**
 * 单次导入、单个规格的本地素材包。
 *
 * @param offerId 1688 商品编号
 * @param skuId 当前选定规格
 * @param original 采集器关联到选定规格的原图及准备结果
 * @param candidates 排除已知规格图后的去重候选，图中对象仍待核对
 */
public record SkuMaterialBundle(
        String offerId,
        String skuId,
        SkuMaterial original,
        List<SkuMaterial> candidates
) {
}
