package com.ozonagent.analysis.model;

import java.util.List;

/**
 * 一次选定 SKU 的商品事实清单。
 *
 * @param offerId 商品标识
 * @param skuId 当前选定的规格
 * @param skuName 插件记录的规格名称
 * @param reasoningModel 本次实际调用的视觉模型，纯文字提取时为空
 * @param analyzedAssetIds 分析覆盖的素材 ID，保留当前素材包的顺序
 * @param totalVisionImageCount 本轮可分析的素材总数，旧报告或纯文字报告为空
 * @param omittedImageCount 未纳入分析的已保存图片数量
 * @param visionBatchCount 本轮已完成的视觉模型批次数，旧报告可保存原先的批次数
 * @param reusedVisionBatchCount 旧报告中的批次复用数量
 * @param reusedVisionAssetIds 当前报告复用了观察的素材 ID，旧报告或纯文字报告为空
 * @param facts 已确认事实、缺口和待核实的视觉观察
 */
public record ProductAnalysis(
        String offerId,
        String skuId,
        String skuName,
        String reasoningModel,
        List<String> analyzedAssetIds,
        Integer totalVisionImageCount,
        int omittedImageCount,
        Integer visionBatchCount,
        Integer reusedVisionBatchCount,
        List<String> reusedVisionAssetIds,
        List<ProductFact> facts
) {
}
