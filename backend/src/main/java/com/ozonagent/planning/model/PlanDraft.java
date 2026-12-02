package com.ozonagent.planning.model;

import java.util.List;

/** 模型为选定 SKU 返回的结构化计划，须经 Java 校验。 */
public record PlanDraft(
        List<ImagePlan> images, // 按模型确定的阅读顺序排列的单图计划
        List<OmittedImageType> omissions // 没有覆盖的表达目标及其原因，可为空列表
) {
}
