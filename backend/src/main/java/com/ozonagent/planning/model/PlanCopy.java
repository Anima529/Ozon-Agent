package com.ozonagent.planning.model;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 单图引用的一条事实，可同时支持买家可见的俄语文案和中文策划卖点。 */
public record PlanCopy(
        String factId, // 支持该文案的已核实事实 ID
        String text, // 写入图片的俄语文案，空值可仅提供画面证据
        @JsonInclude(JsonInclude.Include.NON_EMPTY) String sellingPoint // 从该事实提炼的购买理由，仅供策划和构图
) {
    /**
     * 创建仅提供文案或画面依据的引用，沿用旧计划的序列化形式。
     *
     * @param factId 依据的事实编号
     * @param text 可印在图上的俄语文案，允许为空
     */
    public PlanCopy(String factId, String text) {
        this(factId, text, null);
    }
}
