package com.ozonagent.analysis.model;

import com.ozonagent.product.model.SkuMaterial;

import java.nio.file.Path;

/**
 * 视觉模型的一张本地输入图。
 *
 * @param material 素材包中的记录，用于标注引用和读取媒体类型
 * @param file 经过下载与解码校验的本地图片
 */
public record VisionImage(
        SkuMaterial material,
        Path file
) {
}
