package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;

import java.text.Normalizer;
import java.util.List;
import java.util.regex.Pattern;

/** 保留模型图片观察，并依据素材来源标记能否用于当前 SKU。 */
final class SkuVisualEvidence {
    private static final Pattern OTHER_VARIANTS = Pattern.compile("多款|其他款|另一款|另款|不同款|各款|两款|所有款");

    /**
     * 收录有出处的模型观察。共用图片仅在观察对象明确吻合时归到当前规格，无需逐条人工确认。
     *
     * @param fact 单条图片观察或文字事实
     * @param skuId 当前选定 SKU
     * @param skuName 当前规格名，可用来核对共用图中明确的同款标签
     * @return 已记录来源和规格归属的图片观察，其他事实保持原样
     */
    static ProductFact qualify(ProductFact fact, String skuId, String skuName) {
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
        String selected = Normalizer.normalize(skuName, Normalizer.Form.NFKC).strip();
        String subject = Normalizer.normalize(fact.subject(), Normalizer.Form.NFKC).strip();
        String selectedBody = selected.split("\\+", 2)[0].strip();
        boolean namedVariant = !selected.isEmpty() && subject.equals(selected);
        // 共用图明确写出同款本体名称时，套装附带项不会改变本体上的测量值。
        boolean namedMeasurement = !selectedBody.isEmpty() && subject.equals(selectedBody) && ImageMeasurements.hasExplicitLabel(fact);
        boolean matchesSku = (original || namedVariant || namedMeasurement) && !OTHER_VARIANTS.matcher(fact.subject()).find();
        return new ProductFact(fact.id(), fact.attribute(), fact.value(), fact.unit(), matchesSku ? skuId : null, fact.subject(),
                FactStatus.OBSERVED, List.of(evidence), null);
    }
}
