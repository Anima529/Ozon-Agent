package com.ozonagent.analysis.model;

/**
 * 可定位到采集文本或具体图片的证据。
 *
 * @param reference 原始 JSON 字段，图片证据使用素材包内的 ID
 * @param excerpt 采集原文片段或图片中读到的文字与可见特征
 * @param position 图内位置，文字字段的证据为空
 */
public record FactEvidence(
        String reference,
        String excerpt,
        String position
) {
}
