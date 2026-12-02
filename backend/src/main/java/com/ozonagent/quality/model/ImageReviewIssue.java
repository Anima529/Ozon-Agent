package com.ozonagent.quality.model;

/** 单张成图上的可定位问题及对应的返工建议。 */
public record ImageReviewIssue(
        String category, // 商品一致性、俄语、事实或视觉检查类别
        String location, // 问题所在画面区域或测量对象
        String detail, // 画面观察、预期依据及具体差异
        String correction // 基于原图和原计划提出的单图修正建议
) {
}
