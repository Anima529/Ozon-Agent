package com.ozonagent.planning.service;

import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.OmittedImageType;
import com.ozonagent.planning.model.PlanDraft;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 记录题目要求的表达目标是否已有安排，允许一张图承担多项目标。 */
final class PlanCoverage {
    private static final List<String> GOALS = List.of("MAIN", "DETAIL", "SELLING_POINT", "FUNCTION", "DIMENSION", "SCENE");

    /** 避免实例化无状态的覆盖检查。 */
    private PlanCoverage() {
    }

    /**
     * 统一常见图型的中英文写法，便于比较自定义图名、兼顾目标与省略说明。
     *
     * @param type 模型返回的图型名称或表达目标
     * @return 对应的标准表达目标，自定义名称保留用于去重
     */
    static String normalize(String type) {
        String label = type.strip().toUpperCase(Locale.ROOT);
        return switch (label) {
            case "主图", "首图" -> "MAIN";
            case "细节图" -> "DETAIL";
            case "卖点图" -> "SELLING_POINT";
            case "功能图" -> "FUNCTION";
            case "尺寸图" -> "DIMENSION";
            case "场景图" -> "SCENE";
            default -> label;
        };
    }

    /**
     * 整理单张图兼顾的目标。已通过事实校验的尺寸标注本身即可覆盖尺寸表达。
     *
     * @param image 模型为单张图提供的类型和额外目标
     * @param hasDimension 校验后的文案是否包含有效的本体尺寸标注
     * @return 去重后的额外目标，省略无尺寸事实的尺寸声明
     */
    static List<String> additionalGoals(ImagePlan image, boolean hasDimension) {
        Set<String> selected = new HashSet<>();
        if (image.covers() != null) {
            for (String goal : image.covers()) {
                if (goal != null && !goal.isBlank()) {
                    selected.add(normalize(goal));
                }
            }
        }
        if (hasDimension) {
            selected.add("DIMENSION");
        } else {
            selected.remove("DIMENSION");
        }
        selected.remove(normalize(image.type()));
        return GOALS.stream().filter(selected::contains).toList();
    }

    /**
     * 找出既未安排进任何图，也没有说明取舍的表达目标。
     *
     * @param draft 图片及说明已通过结构和证据校验的草稿
     * @return 按题目顺序排列的未交代目标
     */
    static List<String> unaddressedGoals(PlanDraft draft) {
        Set<String> addressed = new HashSet<>();
        for (ImagePlan image : draft.images()) {
            addressed.add(normalize(image.type()));
            addressed.addAll(image.covers());
        }
        for (OmittedImageType entry : draft.omissions()) {
            addressed.add(normalize(entry.type()));
        }
        return GOALS.stream().filter(goal -> !addressed.contains(goal)).toList();
    }

    /**
     * 在自动修正仍未交代完整时保留可执行图片，并如实标出未说明的目标。
     *
     * @param draft 已通过证据校验的草稿
     * @return 带齐取舍记录的可执行草稿
     */
    static PlanDraft showUnaddressedGoals(PlanDraft draft) {
        List<String> missing = unaddressedGoals(draft);
        if (missing.isEmpty()) {
            return draft;
        }
        List<OmittedImageType> omissions = new ArrayList<>(draft.omissions());
        for (String goal : missing) {
            omissions.add(new OmittedImageType(goal, "本次规划未覆盖此目标，模型未提供省略理由。"));
        }
        return new PlanDraft(draft.images(), List.copyOf(omissions));
    }
}
