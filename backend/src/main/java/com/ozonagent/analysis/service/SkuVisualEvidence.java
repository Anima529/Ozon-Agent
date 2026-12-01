package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;

import java.util.List;
import java.util.regex.Pattern;

/** 根据已保存的图片观察，识别可用于当前 SKU 的直接可见细节及使用画面。 */
final class SkuVisualEvidence {
    private static final Pattern OBSERVABLE = Pattern.compile(
            "^(?:(?:[\\p{IsHan}]{0,8})(?:纹理|图案|配色|颜色|轮廓|形状|结构|外观)|外观与结构|颜色与图案|"
                    + "固定方式|绑带位置|摆放位置|使用方式|使用动作|操作动作|实拍场景|使用场景)$");
    private static final Pattern UNVERIFIED = Pattern.compile(
            "宣传|标注|材质|耐用|防水|防滑|抗菌|认证|性能|效果|尺寸|[0-9]|无法|疑似|可能");
    private static final Pattern OTHER_VARIANTS = Pattern.compile("多款|其他款|另一款|另款|不同款|各款|两款|多只|两只|所有款");

    /**
     * 核对原图中可直接看见的形状、结构、纹理或使用动作。共用图须在观察对象中明确指出选定规格。
     *
     * @param fact 单条图片观察或文字事实
     * @param skuId 当前选定 SKU
     * @param skuName 当前规格名，可用来核对共用图中明确的同款标签
     * @return 更新了资格的原观察，其余记录保留原状态
     */
    static ProductFact qualify(ProductFact fact, String skuId, String skuName) {
        if (fact.status() != FactStatus.MISSING || fact.evidence() == null || fact.evidence().size() != 1
                || fact.value() == null || fact.subject() == null || fact.unit() != null && !fact.unit().isBlank()
                || fact.attribute() == null
                || !OBSERVABLE.matcher(fact.attribute()).matches()
                || UNVERIFIED.matcher(fact.attribute() + fact.value()).find()) {
            return fact;
        }
        FactEvidence evidence = fact.evidence().getFirst();
        if (evidence.position() == null || evidence.position().isBlank() || evidence.excerpt() == null
                || evidence.excerpt().isBlank() || OTHER_VARIANTS.matcher(fact.subject()).find()) {
            return fact;
        }
        boolean original = "sku".equals(evidence.reference()) && skuId.equals(fact.skuId());
        boolean namedVariant = !skuName.isBlank() && fact.subject().strip().equals(skuName.strip());
        if (!original && !namedVariant) {
            return fact;
        }
        return new ProductFact(fact.id(), fact.attribute(), fact.value(), null, skuId, fact.subject(),
                FactStatus.CONFIRMED, List.of(evidence), null);
    }
}
