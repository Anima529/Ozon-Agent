package com.ozonagent.generation.model;

/** 尺寸标注使用的测量端点，与计划中的一个已核实数值轴对应。 */
public record MeasurementLine(
        Integer captionIndex, // 单图文案在计划中的下标，从 0 开始
        Integer axisIndex, // 该文案的测量轴下标，从 0 开始
        LayoutPoint start, // 实际测量起点
        LayoutPoint end, // 实际测量终点
        double offset // 相对画面短边的有符号偏移，沿起点到终点的法线方向
) {
}
