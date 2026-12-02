package com.ozonagent.generation.dto;

import com.ozonagent.generation.model.ImageRenderView;
import com.ozonagent.quality.model.ImageReviewReport;

/** 一个单图任务的进度。成图就绪和质检结束分别发送，供界面即时更新。 */
public record ImageBatchUpdate(
        String imageId, // 计划中的图片编号
        ImageRenderView image, // 生图或查询后的快照，质检结束时为空
        String reviewRevision, // 即将或已经检查的成图版本，纯生图事件为空
        ImageReviewReport report, // 当前版本的审核结果
        String error // 此图操作发生异常时的可展示说明
) {
}
