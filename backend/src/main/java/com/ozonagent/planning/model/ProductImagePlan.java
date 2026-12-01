package com.ozonagent.planning.model;

import com.ozonagent.analysis.model.ProductFact;

import java.util.List;

/** 已校验并保存的一套俄语商品图计划。 */
public record ProductImagePlan(
        String offerId, // 本次导入的 1688 商品编号
        String skuId, // 本套图绑定的规格编号
        String skuName, // 商品报告中的规格名称
        String reasoningModel, // 生成套图计划的模型
        List<ImagePlan> images, // 已校验的图片计划，按套图顺序排列
        List<OmittedImageType> omissions, // 没有安排的图型及其原因
        List<ProductFact> facts // 当前计划实际引用的事实快照，保留原始证据
) {
}
