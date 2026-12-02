package com.ozonagent.generation.model;

import java.util.UUID;

/** 单图当前重生成版本与启动时可预览的成图。 */
public record ImageRevision(
        UUID id, // 客户端每次明确点击生成的操作 ID，用于重复请求去重
        String previousArtifactRevision // 上一张可下载成图的版本，之前还未成功时为空
) {
}
