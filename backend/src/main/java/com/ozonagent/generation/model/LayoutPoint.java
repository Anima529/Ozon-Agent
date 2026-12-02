package com.ozonagent.generation.model;

/** 原图内核对过的点位。 */
public record LayoutPoint(
        double x, // 相对原图宽度的位置，范围为 0 到 1
        double y // 相对原图高度的位置，范围为 0 到 1
) {
}
