package com.ozonagent.generation.model;

import java.util.List;

/** 当前计划版本及其逐图生成进度。 */
public record GenerationView(
        String planVersion, // 套图计划内容的摘要
        List<ImageRenderView> images // 按计划顺序排列的单图状态
) {
}
