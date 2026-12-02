package com.ozonagent.planning.dto;

import com.ozonagent.planning.model.ImagePlan;

/** 保存工作台单张图片的规划修改。 */
public record PlanEditRequest(
        String revision, // 用户打开编辑器时的版本
        ImagePlan image // 当前图卡的构图、参考素材及文案
) {
}
