package com.ozonagent.planning.model;

import java.util.List;

/** 模型为选定 SKU 返回的结构化计划，须经 Java 校验。 */
public record PlanDraft(
        List<ImagePlan> images, // 按预计上架顺序排列的单图计划，首项为主图
        List<OmittedImageType> omissions // 未安排的图型和原因
) {
}
