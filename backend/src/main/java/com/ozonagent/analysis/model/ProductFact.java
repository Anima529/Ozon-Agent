package com.ozonagent.analysis.model;

import java.util.List;

/**
 * 商品理解阶段输出的一个事实或待核实项。
 *
 * @param id 当前报告内唯一的记录标识
 * @param attribute 属性名称
 * @param value 原文值或待核实的候选值，缺少数值时为空
 * @param unit 尺寸等数值的单位，可为空
 * @param skuId 当前事实适用的 SKU，页面通用属性为空
 * @param subject 描述对象，例如商品本体或套装附带项
 * @param status 证据核对状态
 * @param evidence 可复核的来源
 * @param reason 待核实或冲突的原因，已确认时为空
 */
public record ProductFact(
        String id,
        String attribute,
        String value,
        String unit,
        String skuId,
        String subject,
        FactStatus status,
        List<FactEvidence> evidence,
        String reason
) {
}
