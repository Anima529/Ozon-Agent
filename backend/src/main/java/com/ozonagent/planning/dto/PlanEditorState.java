package com.ozonagent.planning.dto;

import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.planning.model.ProductImagePlan;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.List;
import java.util.Map;

/** 工作台的有效计划、人工修改前的模型原稿以及可选证据。 */
public record PlanEditorState(
        String revision, // 用于阻止覆盖其他页面的新修改
        ProductImagePlan plan, // 生图、质检和导出实际采用的版本
        ProductImagePlan modelOriginal, // 人工修改前的原稿，尚未修改时为空
        List<ProductFact> availableFacts, // 允许引用的商品事实快照
        List<String> materialIds, // 本次规划可选的本地参考图
        @JsonIgnore Map<String, String> imageVersions // 沿用其他计划版本中单图产物的目录索引
) {
}
