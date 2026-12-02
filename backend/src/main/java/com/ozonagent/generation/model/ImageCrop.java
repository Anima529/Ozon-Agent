package com.ozonagent.generation.model;

/** 使用原图实际像素的裁切范围。 */
public record ImageCrop(
        LayoutPoint topLeft, // 裁切区域左上角
        LayoutPoint bottomRight // 裁切区域右下角
) {
}
