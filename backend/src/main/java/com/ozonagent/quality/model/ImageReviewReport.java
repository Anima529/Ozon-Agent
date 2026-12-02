package com.ozonagent.quality.model;

import java.util.List;

/** 与一次发布的成图绑定的质检报告。 */
public record ImageReviewReport(
        ImageReviewStatus status, // 模型的审核结论或对调用状态的说明
        List<ImageReviewIssue> issues, // 需修正或复核的画面问题
        String model, // 实际调用的审核模型，未配置时为空
        String message, // 审核失败时的安全诊断提示
        long checkedAt // 审核结果保存的 Unix 毫秒，审核中为零
) {
}
