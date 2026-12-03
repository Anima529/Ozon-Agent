package com.ozonagent.quality.dto;

import com.ozonagent.quality.model.ImageReviewIssue;

/** 修改一条有稳定编号的质检意见，以编辑前的完整内容检测并发冲突。 */
public record ReviewIssueChangeRequest(
        long checkedAt, // 原始模型报告的审核时间，单位为 Unix 毫秒
        ImageReviewIssue previous, // 编辑时看到的内容，新增或恢复已删除意见时为空
        ImageReviewIssue issue // 目标内容，删除时为空
) {
}
