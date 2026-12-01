package com.ozonagent.planning.model;

import java.util.List;

/** 一张图的表达目标、构图、底图和俄语文案。 */
public record ImagePlan(
        String imageId, // 后端按计划顺序分配的单图 ID，模型草稿可留空
        PlanImageType type, // 图片类型及对应的表达分工
        String objective, // 本张图的表达任务，供工作台查看
        String composition, // 画面布局与构图要求，供后续生成使用
        PlanSourceMode sourceMode, // 使用原图排版或带参考图生成
        String materialId, // 当前 SKU 素材包中可用的图片编号
        List<PlanCopy> copy // 图片上的俄语文案和事实引用
) {
}
