package com.ozonagent.quality.dto;

/** 修改指定成图的一条质检文字，同时核对用户开始编辑时所见的报告。 */
public record ReviewIssueEditRequest(
        long checkedAt, // 原模型报告的审核时间，单位为 Unix 毫秒
        String previousDetail, // 编辑前的问题说明，用于检测并发修改
        String previousCorrection, // 编辑前的修正建议
        String detail, // 要保存的问题说明
        String correction // 要保存的修正建议
) {
}
