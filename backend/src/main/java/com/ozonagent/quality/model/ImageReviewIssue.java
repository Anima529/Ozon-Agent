package com.ozonagent.quality.model;

import java.util.Set;

/** 单张成图上的可定位问题及对应的返工建议。 */
public record ImageReviewIssue(
        String category, // 商品一致性、俄语、事实或视觉检查类别
        String location, // 问题所在画面区域或测量对象
        String detail, // 画面观察、预期依据及具体差异
        String correction // 基于原图和原计划提出的单图修正建议
) {
    private static final Set<String> CATEGORIES = Set.of("PRODUCT", "COPY", "FACT", "VISUAL");

    /**
     * 校验模型输出和人工意见都包含可定位的问题和可执行的修正建议。
     *
     * @return 类别已知且三个文本字段均有效时为真
     */
    public boolean hasValidFields() {
        return category != null && CATEGORIES.contains(category)
                && usableText(location) && usableText(detail) && usableText(correction);
    }

    /**
     * 核对单个质检文本字段的长度和内容。
     *
     * @param value 画面位置、质检意见或修正建议
     * @return 文本非空且不超过 500 字时为真
     */
    private static boolean usableText(String value) {
        return value != null && !value.isBlank() && value.length() <= 500;
    }
}
