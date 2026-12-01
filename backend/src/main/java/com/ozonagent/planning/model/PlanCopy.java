package com.ozonagent.planning.model;

/** 一条可直接用于成图的俄语文案及其事实引用。 */
public record PlanCopy(
        String factId, // 支持该文案的已核实事实 ID
        String text // 写入图片的俄语短句，尺寸草稿由后端填入实际数值
) {
}
