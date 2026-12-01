package com.ozonagent.analysis.model;

import java.util.List;

/**
 * 同一 SKU 的多批视觉结果。
 *
 * @param model 本轮所用的视觉模型
 * @param analyzedAssetIds 已分析素材的有序 ID
 * @param findings 各批有来源的观察
 * @param totalImageCount 本轮可分析的素材总数，包含缓存可复用的图片
 * @param omittedCount 超出单批字节上限而无法发送的候选图数量
 * @param batchCount 本轮已完成的模型批次数
 * @param reusedAssetIds 复用已有观察的当前素材 ID，含本轮同内容的重复素材
 */
public record VisionBatchResult(
        String model,
        List<String> analyzedAssetIds,
        List<VisionFinding> findings,
        int totalImageCount,
        int omittedCount,
        int batchCount,
        List<String> reusedAssetIds
) {
}
