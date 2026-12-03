package com.ozonagent.planning.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.OmittedImageType;
import com.ozonagent.planning.model.PlanCopy;
import com.ozonagent.planning.model.PlanDraft;
import com.ozonagent.planning.model.PlanSourceMode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 校验套图的结构、当前规格素材、文案引用与参数来源。 */
@Component
public class ProductPlanValidator {
    /**
     * 从分析报告中挑出有证据的已确认事实。保留共用图的观察对象和来源，供模型判断是否适用于当前款。
     *
     * @param candidates 商品理解报告的全部事实
     * @param skuId 当前规划的规格 ID
     * @param savedMaterialIds 当前素材包中实际可读取的图片 ID
     * @return 按报告顺序排列的可用事实，以事实 ID 建索引
     */
    public Map<String, ProductFact> eligibleFacts(
            List<ProductFact> candidates, String skuId, Set<String> savedMaterialIds
    ) {
        Map<String, ProductFact> usable = new LinkedHashMap<>();
        for (ProductFact fact : candidates) {
            if (fact == null || (fact.status() != FactStatus.CONFIRMED && fact.status() != FactStatus.OBSERVED) || blank(fact.id())
                    || blank(fact.attribute()) || blank(fact.value()) || blank(fact.subject()) || fact.evidence() == null) {
                continue;
            }
            boolean scoped = skuId.equals(fact.skuId());
            if (!scoped && fact.skuId() != null) {
                continue;
            }
            if (!fact.evidence().isEmpty()
                    && fact.evidence().stream().allMatch(source -> supports(source, scoped, savedMaterialIds))) {
                usable.put(fact.id(), fact);
            }
        }
        return usable;
    }

    /**
     * 确认事实来源可定位。页面通用文字只接纳商品级描述，规格字段须绑定 SKU，共用图片须属于本次已保存的素材。
     *
     * @param evidence 单条来源记录
     * @param scoped 事实是否已明确归属当前 SKU
     * @param savedMaterialIds 当前可访问的图片 ID
     * @return 该证据可用于当前计划时为 true
     */
    private boolean supports(FactEvidence evidence, boolean scoped, Set<String> savedMaterialIds) {
        if (evidence == null || blank(evidence.reference()) || blank(evidence.excerpt())) {
            return false;
        }
        if (!blank(evidence.position())) {
            return savedMaterialIds.contains(evidence.reference()) && (scoped || !"sku".equals(evidence.reference()));
        }
        return scoped || "description".equals(evidence.reference()) || "productName".equals(evidence.reference());
    }

    /**
     * 检查计划能否执行并定位来源；图型取舍、参数表达和文案排版由规划者决定。
     *
     * @param draft 模型或人工提交的计划
     * @param usableFacts 当前商品与款式可参考的事实索引
     * @param allowedMaterials 本次素材包内的图片编号
     * @return 保留设计内容并按顺序分配本地图片编号的计划
     */
    public PlanDraft validate(PlanDraft draft, Map<String, ProductFact> usableFacts, Set<String> allowedMaterials) {
        if (draft == null || draft.images() == null || draft.images().isEmpty()) {
            throw new IllegalArgumentException("计划至少需要一张图");
        }
        List<ImagePlan> images = new ArrayList<>();
        for (ImagePlan image : draft.images()) {
            images.add(validateImage("image-" + (images.size() + 1), image, usableFacts, allowedMaterials));
        }
        List<OmittedImageType> omissions = draft.omissions() == null ? List.of() : draft.omissions();
        for (OmittedImageType entry : omissions) {
            if (entry == null || blank(entry.type()) || blank(entry.reason())) {
                throw new IllegalArgumentException("省略说明需要包含图型和原因");
            }
        }
        boolean hasSellingPoint = images.stream().flatMap(image -> image.copy().stream())
                .anyMatch(caption -> caption.sellingPoint() != null);
        boolean explainsOmission = omissions.stream()
                .anyMatch(entry -> "SELLING_POINT".equalsIgnoreCase(entry.type()) || "卖点图".equals(entry.type()));
        if (!hasSellingPoint && !explainsOmission) {
            throw new IllegalArgumentException("请在承载卖点的图片 copy 条目中填写 sellingPoint 并引用 factId；"
                    + "确无依据时，在 omissions 中用 SELLING_POINT 说明原因");
        }
        return new PlanDraft(List.copyOf(images), List.copyOf(omissions));
    }

    /**
     * 核对单张图的结构、参考图与事实引用，编号由调用方按模型顺序或当前编辑目标提供。
     *
     * @param imageId 当前图片在计划中的编号
     * @param image 单张图片的草稿
     * @param usableFacts 当前款可引用的事实
     * @param allowedMaterials 当前素材包中的图片编号
     * @return 具有固定编号的单图计划
     */
    public ImagePlan validateImage(String imageId, ImagePlan image, Map<String, ProductFact> usableFacts,
                                   Set<String> allowedMaterials) {
        if (image == null || blank(image.type()) || blank(image.objective()) || blank(image.composition())) {
            throw new IllegalArgumentException("请填写每张图的类型、表达目标和构图");
        }
        if (blank(image.materialId()) || !allowedMaterials.contains(image.materialId())) {
            throw new IllegalArgumentException(image.type() + " 引用的素材不在当前规格的素材包中");
        }
        List<PlanCopy> captions = new ArrayList<>();
        for (PlanCopy caption : image.copy() == null ? List.<PlanCopy>of() : image.copy()) {
            if (caption == null || blank(caption.factId()) || !usableFacts.containsKey(caption.factId())) {
                throw new IllegalArgumentException(image.type() + " 的文案引用了未知或不可用的事实");
            }
            String sellingPoint = blank(caption.sellingPoint()) ? null : caption.sellingPoint().strip();
            captions.add(new PlanCopy(caption.factId(), caption.text() == null ? "" : caption.text(), sellingPoint));
        }
        List<String> covers = image.covers() == null ? List.of() : image.covers();
        if (covers.stream().anyMatch(this::blank)) {
            throw new IllegalArgumentException("兼顾目标的名称不能为空");
        }
        return new ImagePlan(imageId, image.type(), image.objective(),
                image.composition(), PlanSourceMode.REFERENCE_GENERATION, image.materialId(),
                List.copyOf(captions), null, covers.isEmpty() ? null : List.copyOf(covers));
    }

    /**
     * 判断必填文本是否缺失。
     *
     * @param value 待检查的名称、内容或证据片段
     * @return 空值或仅有空白时为 true
     */
    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
