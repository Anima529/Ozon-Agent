package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;

import java.util.List;

/** 保留模型图片观察，并依据素材来源标记能否用于当前 SKU。 */
final class SkuVisualEvidence {

    /**
     * 收录有出处的模型观察。规格原图标明款式，共用图保留观察对象供规划判断。
     *
     * @param fact 单条图片观察或文字事实
     * @param skuId 当前选定 SKU
     * @return 已记录来源和规格归属的图片观察，其他事实保持原样
     */
    static ProductFact qualify(ProductFact fact, String skuId) {
        if ("product-dimensions".equals(fact.id()) || fact.status() == FactStatus.CONFLICTING
                || fact.evidence() == null || fact.evidence().size() != 1
                || fact.value() == null || fact.subject() == null || fact.attribute() == null) {
            return fact;
        }
        FactEvidence evidence = fact.evidence().getFirst();
        if (evidence.position() == null || evidence.position().isBlank() || evidence.excerpt() == null
                || evidence.excerpt().isBlank()) {
            return fact;
        }
        boolean original = "sku".equals(evidence.reference()) && skuId.equals(fact.skuId());
        // 历史记录可能由名称匹配写过当前 SKU；共用图恢复为商品级，显式属于其他款的记录保留原归属。
        String scope = original || !skuId.equals(fact.skuId()) ? fact.skuId() : null;
        return new ProductFact(fact.id(), fact.attribute(), fact.value(), fact.unit(), scope, fact.subject(),
                FactStatus.OBSERVED, List.of(evidence), null);
    }
}
