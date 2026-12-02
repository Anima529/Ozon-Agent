package com.ozonagent.quality.model;

import java.util.List;

/** 与一次发布的成图绑定的质检报告。 */
public record ImageReviewReport(
        ImageReviewStatus status, // 模型的审核结论或对调用状态的说明
        List<ImageReviewIssue> issues, // 需修正或复核的画面问题
        String model, // 实际调用的审核模型，未配置时为空
        String message, // 审核失败时的安全诊断提示
        long checkedAt, // 模型审核结果保存的 Unix 毫秒，审核中为零
        List<ImageReviewIssue> modelIssues // 有人工修改时保留全部原文，顺序与 issues 一致
) {
    /**
     * 创建尚无人工修改的模型报告或审核状态。
     *
     * @param status 模型审核结论或调用状态
     * @param issues 模型列出的画面问题
     * @param model 审核模型名称
     * @param message 技术失败提示
     * @param checkedAt 模型审核完成时间，单位为 Unix 毫秒
     */
    public ImageReviewReport(ImageReviewStatus status, List<ImageReviewIssue> issues, String model,
                             String message, long checkedAt) {
        this(status, issues, model, message, checkedAt, null);
    }
}
