package com.ozonagent.planning.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** 一张图的表达目标、构图、参考素材和俄语文案。 */
public record ImagePlan(
        String imageId, // 后端按计划顺序分配的单图 ID，模型草稿可留空
        String type, // 模型为图片选定的表达类型，允许扩展
        String objective, // 本张图的表达任务，供工作台查看
        String composition, // 画面布局与构图要求，供后续生成使用
        PlanSourceMode sourceMode, // 模型整图生成或历史计划中的原图排版
        String materialId, // 当前 SKU 素材包中可用的图片编号
        List<PlanCopy> copy, // 图片上的俄语文案和事实引用
        @JsonInclude(JsonInclude.Include.NON_NULL) String textPlacement, // 仅供旧计划按原内容恢复生成版本
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> covers // 本图兼顾的其他表达目标，历史计划可为空
) {
    /**
     * 构造使用自由构图描述的计划。
     *
     * @param imageId 单图编号
     * @param type 图片类型
     * @param objective 表达目标
     * @param composition 构图与排版描述
     * @param sourceMode 制图方式
     * @param materialId 参考素材编号
     * @param copy 俄语文案及事实引用
     */
    public ImagePlan(String imageId, String type, String objective, String composition, PlanSourceMode sourceMode,
                     String materialId, List<PlanCopy> copy) {
        this(imageId, type, objective, composition, sourceMode, materialId, copy, null, null);
    }
}
