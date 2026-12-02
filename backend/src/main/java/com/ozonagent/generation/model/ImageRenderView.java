package com.ozonagent.generation.model;

import com.ozonagent.quality.model.ImageReviewReport;

/** 返回工作台的单图进度。 */
public record ImageRenderView(
        String imageId, // 当前计划中的单图编号
        RenderStatus status, // 已保存的进度
        long nextCheckAt, // 可以继续查询的 Unix 毫秒
        String message, // 进度或失败原因
        boolean legacyLayout, // 该图正在使用切换前的本地排版记录
        String attemptId, // 当前生成版本，未开始时为空，提交新版时用于防止过期页面重复付费
        String artifactRevision, // 当前可以预览的成图版本，可以指向上一张成功图片
        String previousArtifactRevision, // 当前新版完成后可对照下载的上一张成功图片
        boolean canRegenerate, // 当前是否允许启动单图新操作
        ImageReviewReport review // 当前可预览成图的质检结果，尚未审核时为空
) {
}
