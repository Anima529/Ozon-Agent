package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.ProductAnalysis;
import com.ozonagent.analysis.model.ProductFact;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** 从已有视觉证据识别需更换的源图，供规划与成图使用同一条规则。 */
public final class SourceImageReview {
    private static final Pattern WATERMARK = Pattern.compile("水印|\\bwatermarks?\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ABSENT = Pattern.compile(
            "(?:未|无|没有|不含|不见)[^，。；、,.]{0,8}水印|\\b(?:no|without)\\s+(?:visible\\s+)?watermarks?\\b",
            Pattern.CASE_INSENSITIVE);

    /** 避免创建无状态的素材规则对象。 */
    private SourceImageReview() {
    }

    /**
     * 读取包含水印线索的图片 ID。使用图内证据，允许沿用已有视觉缓存。
     *
     * @param report 已保存的商品报告，可包含文字事实和图片观察
     * @return 有具体图内位置的水印线索对应的素材 ID，未覆盖的图片需人工检查
     */
    public static Set<String> watermarkedMaterials(ProductAnalysis report) {
        Set<String> flagged = new HashSet<>();
        for (ProductFact fact : report.facts()) {
            for (FactEvidence evidence : fact.evidence()) {
                if (evidence.position() == null || evidence.position().isBlank() || evidence.reference() == null) {
                    continue;
                }
                String observation = String.join(" ",
                        fact.attribute() == null ? "" : fact.attribute(),
                        fact.value() == null ? "" : fact.value(),
                        evidence.excerpt() == null ? "" : evidence.excerpt());
                if (WATERMARK.matcher(observation).find() && !ABSENT.matcher(observation).find()) {
                    flagged.add(evidence.reference());
                }
            }
        }
        return Set.copyOf(flagged);
    }
}
