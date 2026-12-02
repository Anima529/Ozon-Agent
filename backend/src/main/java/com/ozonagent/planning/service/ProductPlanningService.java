package com.ozonagent.planning.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.ProductAnalysis;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.analysis.service.ProductAnalysisService;
import com.ozonagent.analysis.service.SourceImageReview;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.PlanCopy;
import com.ozonagent.planning.model.PlanDraft;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.product.model.SkuMaterialBundle;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuMaterialBundleService;
import com.ozonagent.storage.ImagePlanStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 组织商品事实、可用图片和推理模型，产出单个 SKU 的套图计划。 */
@Service
public class ProductPlanningService {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProductPlanningService.class);
    private final ProductAnalysisService analysis;
    private final SkuAssetService assets;
    private final SkuMaterialBundleService bundles;
    private final PlanningModelClient model;
    private final ProductPlanValidator validator;
    private final ImagePlanStore store;
    private final ObjectMapper mapper;

    /**
     * 组装规划流程所需的事实、素材、模型和计划存储。
     *
     * @param analysis 已保存商品事实的读取入口
     * @param assets 当前规格原图定位服务
     * @param bundles 规格素材包读取服务
     * @param model 商品规划模型适配器
     * @param validator 事实、素材和文案校验
     * @param store 已校验计划存储
     * @param mapper 规划输入序列化器
     */
    public ProductPlanningService(
            ProductAnalysisService analysis,
            SkuAssetService assets,
            SkuMaterialBundleService bundles,
            PlanningModelClient model,
            ProductPlanValidator validator,
            ImagePlanStore store,
            ObjectMapper mapper
    ) {
        this.analysis = analysis;
        this.assets = assets;
        this.bundles = bundles;
        this.model = model;
        this.validator = validator;
        this.store = store;
        this.mapper = mapper;
    }

    /**
     * 读取事实和素材，调用模型并校验引用。只有通过校验的计划会发布到本地。
     *
     * @param importId 当前商品的导入 ID
     * @param skuId 用户选定的规格 ID
     * @return 已保存的套图计划，附实际引用的证据
     * @throws IOException 原有事实、素材清单或计划文件无法读写
     */
    public ProductImagePlan create(UUID importId, String skuId) throws IOException {
        // 1. 依赖指向同次导入、同一规格的已完成分析和素材。
        ProductAnalysis report = analysis.read(importId, skuId);
        SkuMaterialBundle bundle = bundles.read(importId, skuId);
        if (!skuId.equals(report.skuId()) || !skuId.equals(bundle.skuId()) || !report.offerId().equals(bundle.offerId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "事实报告和素材包的商品或规格不一致。");
        }
        Set<String> savedMaterials = savedMaterialIds(importId, skuId, bundle);
        Set<String> watermarked = SourceImageReview.watermarkedMaterials(report);
        if (watermarked.contains("sku")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "规格原图存在水印线索，请准备干净的同款原图再规划。");
        }
        Map<String, ProductFact> usableFacts = validator.eligibleFacts(report.facts(), skuId, savedMaterials);
        // 图片上的原文尺寸可以核对数值。带水印的图仍不能作为提交给生图模型的参考图。
        usableFacts.values().removeIf(fact -> fact.evidence().stream().anyMatch(source -> watermarked.contains(source.reference()))
                && validator.dimensionLabel(fact, skuId) == null);
        if (usableFacts.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前规格缺少可用于规划的已核实事实。");
        }

        // 2. 共用图片只有在已确认事实中明确归属本 SKU 后，才可以作为生成依据。
        Set<String> allowedMaterials = new LinkedHashSet<>();
        allowedMaterials.add("sku");
        for (ProductFact fact : usableFacts.values()) {
            for (FactEvidence evidence : fact.evidence()) {
                if (evidence.position() != null && !evidence.position().isBlank() && !watermarked.contains(evidence.reference())) {
                    allowedMaterials.add(evidence.reference());
                }
            }
        }
        String input = mapper.writeValueAsString(new PlanningInput(
                List.copyOf(usableFacts.values()), List.copyOf(allowedMaterials), validator.dimensionLabels(usableFacts, skuId)
        ));

        // 3. 先验证模型结果，再保存计划和它实际引用的事实快照。
        PlanDraft checked = checkedDraft(input, skuId, usableFacts, allowedMaterials);
        Map<String, ProductFact> referenced = new LinkedHashMap<>();
        for (ImagePlan image : checked.images()) {
            for (PlanCopy copy : image.copy()) {
                referenced.putIfAbsent(copy.factId(), usableFacts.get(copy.factId()));
            }
        }
        ProductImagePlan plan = new ProductImagePlan(
                report.offerId(), skuId, report.skuName(), model.configuredModel(), checked.images(),
                checked.omissions(), List.copyOf(referenced.values())
        );
        store.save(importId, plan);
        return plan;
    }

    /**
     * 选出本地已保存的素材，并要求有可用的规格原图才开始规划。
     *
     * @param importId 当前商品导入 ID
     * @param skuId 当前选定规格 ID
     * @param bundle 该规格的素材清单
     * @return 可读文件对应的图片 ID
     */
    private Set<String> savedMaterialIds(UUID importId, String skuId, SkuMaterialBundle bundle) {
        Path original = assets.assetDirectory(importId, skuId).resolve("image");
        if (bundle.original().asset() == null || !Files.isRegularFile(original)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先准备选定 SKU 的规格原图再规划套图。");
        }
        Set<String> available = new LinkedHashSet<>();
        available.add("sku");
        for (SkuMaterial candidate : bundle.candidates()) {
            if (candidate.asset() != null && Files.isRegularFile(bundles.candidateFile(importId, candidate))) {
                available.add(candidate.id());
            }
        }
        return available;
    }

    /**
     * 对结构、事实或未解释的覆盖缺口最多修正一次。已有可执行草稿时，修正失败只保留明确的缺口提示。
     *
     * @param input 当前 SKU 已核实事实和素材的 JSON
     * @param skuId 当前选定规格
     * @param facts 允许使用的事实索引
     * @param materials 允许使用的素材 ID
     * @return 后端校验通过的完整草稿
     */
    private PlanDraft checkedDraft(String input, String skuId, Map<String, ProductFact> facts, Set<String> materials) {
        PlanDraft first = null;
        List<String> missing = List.of();
        String correction;
        try {
            first = validator.validate(model.draft(input, null), facts, materials, skuId);
            missing = PlanCoverage.unaddressedGoals(first);
            if (missing.isEmpty()) {
                return first;
            }
            correction = "以下表达目标既没有安排，也没有说明省略原因：" + String.join("、", missing)
                    + "。利用已有证据补进独立图或组合图，证据不足时给出具体原因";
        } catch (IllegalArgumentException firstFailure) {
            correction = firstFailure.getMessage();
        }

        try {
            PlanDraft revised = validator.validate(model.draft(input, correction), facts, materials, skuId);
            if (first == null || PlanCoverage.unaddressedGoals(revised).size() < missing.size()) {
                return PlanCoverage.showUnaddressedGoals(revised);
            }
        } catch (IllegalArgumentException secondFailure) {
            if (first == null) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "套图规划自动修正一次后仍未成功。" + secondFailure.getMessage() + "。");
            }
            LOGGER.debug("套图覆盖修正的草稿未通过校验，保留首次可执行草稿，skuId={}", skuId);
        } catch (ResponseStatusException providerFailure) {
            if (first == null) {
                throw providerFailure;
            }
            LOGGER.warn("套图覆盖修正的模型请求失败，保留首次可执行草稿，skuId={}，status={}",
                    skuId, providerFailure.getStatusCode());
        }
        return PlanCoverage.showUnaddressedGoals(first);
    }

    /** 传给模型的结构化输入，仅包含可用于当前套图的证据与素材。 */
    private record PlanningInput(
            List<ProductFact> facts, // 已核实商品事实，含原始证据
            List<String> materialIds, // 允许使用的当前 SKU 素材编号
            Map<String, String> dimensionLabels // 可用的本体尺寸事实 ID 及其规范俄语写法
    ) {
    }
}
