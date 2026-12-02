package com.ozonagent.planning.service;

import com.ozonagent.analysis.model.ProductAnalysis;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.analysis.model.FactStatus;
import java.util.ArrayList;
import com.ozonagent.analysis.service.ProductAnalysisService;
import com.ozonagent.planning.dto.PlanEditRequest;
import com.ozonagent.planning.dto.PlanEditorState;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.PlanCopy;
import com.ozonagent.planning.model.PlanDraft;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.product.model.SkuMaterialBundle;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuMaterialBundleService;
import com.ozonagent.storage.ImagePlanStore;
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
        String revision = store.revision(importId, skuId);
        ProductAnalysis report = analysis.read(importId, skuId);
        SkuMaterialBundle bundle = bundles.read(importId, skuId);
        if (!skuId.equals(report.skuId()) || !skuId.equals(bundle.skuId()) || !report.offerId().equals(bundle.offerId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "事实报告和素材包的商品或规格不一致。");
        }
        Set<String> savedMaterials = savedMaterialIds(importId, skuId, bundle);
        Map<String, ProductFact> usableFacts = validator.eligibleFacts(report.facts(), skuId, savedMaterials);
        if (usableFacts.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前规格缺少有来源的商品事实。");
        }

        // 2. 共用图保留观察对象和图内位置；模型结合选款和原始证据判断适用性。
        String input = mapper.writeValueAsString(new PlanningInput(skuId, report.skuName(),
                List.copyOf(usableFacts.values()), List.copyOf(savedMaterials), report.facts().stream()
                        .filter(fact -> (fact.skuId() == null || skuId.equals(fact.skuId()))
                                && (fact.status() == FactStatus.MISSING || fact.status() == FactStatus.CONFLICTING))
                        .toList()));

        // 3. 只对结构或引用异常重试一次；模型负责事实解释和六类图型取舍。
        PlanDraft checked;
        try {
            checked = validator.validate(model.draft(input, null), usableFacts, savedMaterials);
        } catch (IllegalArgumentException rejected) {
            try {
                checked = validator.validate(model.draft(input, rejected.getMessage()), usableFacts, savedMaterials);
            } catch (IllegalArgumentException secondFailure) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "套图规划自动修正一次后仍未成功。" + secondFailure.getMessage() + "。");
            }
        }
        ProductImagePlan plan = assemble(report.offerId(), skuId, report.skuName(), model.configuredModel(), checked, usableFacts);
        store.publish(importId, revision, plan, null, List.copyOf(usableFacts.values()), List.copyOf(savedMaterials));
        return plan;
    }

    /**
     * 校验卡片提交的内容，只替换路径指定的那一张图。
     *
     * @param importId 商品导入标识
     * @param skuId 当前规格
     * @param imageId 用户正在编辑的图片编号
     * @param request 单图草稿和打开时的版本
     * @return 更新后的计划
     * @throws IOException 读取或保存失败
     */
    public PlanEditorState edit(UUID importId, String skuId, String imageId, PlanEditRequest request) throws IOException {
        if (request == null || request.image() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提交当前图片的规划。");
        }
        if (request.image().imageId() != null && !imageId.equals(request.image().imageId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "图卡与提交的图片编号不一致。");
        }
        return updateImage(importId, skuId, imageId, request.revision(), request.image());
    }

    /**
     * 恢复指定图卡的模型原文，保留其他图的人工修改。
     *
     * @param importId 商品导入标识
     * @param skuId 当前规格
     * @param imageId 被还原的单图编号
     * @param revision 用户看到的编辑版本
     * @return 更新后的计划
     * @throws IOException 读取或保存失败
     */
    public PlanEditorState restore(UUID importId, String skuId, String imageId, String revision) throws IOException {
        return updateImage(importId, skuId, imageId, revision, null);
    }

    /**
     * 在已保存的套图中定位目标图，沿用原顺序、省略说明和其他图的证据。
     *
     * @param importId 商品导入标识
     * @param skuId 当前规格
     * @param imageId 当前卡片编号
     * @param revision 操作基于的版本
     * @param draft 修改后的单图，恢复模型原文时为空
     * @return 已发布的有效计划，内容相同时直接返回当前状态
     * @throws IOException 计划读写失败
     */
    private PlanEditorState updateImage(UUID importId, String skuId, String imageId, String revision,
                                        ImagePlan draft) throws IOException {
        PlanEditorState state = store.editor(importId, skuId);
        if (!state.revision().equals(revision)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "套图计划已变更，请重新载入最新计划。");
        }
        ProductImagePlan current = state.plan();
        ProductImagePlan original = state.modelOriginal() == null ? current : state.modelOriginal();
        ImagePlan target = current.images().stream().filter(image -> imageId.equals(image.imageId())).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "当前计划中没有这张图。"));
        ImagePlan source = original.images().stream().filter(image -> imageId.equals(image.imageId())).findFirst().orElse(null);
        Map<String, ProductFact> facts = new LinkedHashMap<>();
        for (ProductFact fact : state.availableFacts()) {
            facts.put(fact.id(), fact);
        }
        ImagePlan replacement = source;
        if (draft != null) {
            try {
                replacement = validator.validateImage(imageId, draft, facts, Set.copyOf(state.materialIds()));
            } catch (IllegalArgumentException invalid) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
            }
            if (sameDesign(source, replacement)) {
                replacement = source;
            }
        } else if (source == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "这张图由人工新增，没有对应的模型原文。");
        }
        if (target.equals(replacement) || draft != null && sameDesign(target, replacement)) {
            return state;
        }
        List<ImagePlan> images = new ArrayList<>(current.images());
        images.set(images.indexOf(target), replacement);
        // 恢复最后一张时直接取原稿，保留旧版事实快照顺序和历史排版字段。
        ProductImagePlan changed = original;
        if (!original.images().equals(images) || !original.omissions().equals(current.omissions())) {
            changed = assemble(current.offerId(), skuId, current.skuName(), current.reasoningModel(),
                    new PlanDraft(images, current.omissions()), facts);
        }
        return store.publishImageEdit(importId, state, changed, original, imageId);
    }

    /**
     * 对比卡片可编辑的字段。旧计划的兼顾目标可能为空，与空列表表示同一设计。
     *
     * @param baseline 原计划或模型原稿中的图
     * @param image 通过校验的单图
     * @return 所有可编辑内容相同时为真
     */
    private boolean sameDesign(ImagePlan baseline, ImagePlan image) {
        return baseline != null && baseline.type().equals(image.type()) && baseline.objective().equals(image.objective())
                && baseline.composition().equals(image.composition()) && baseline.materialId().equals(image.materialId())
                && baseline.copy().equals(image.copy())
                && (baseline.covers() == null ? List.of() : baseline.covers()).equals(
                        image.covers() == null ? List.of() : image.covers());
    }

    /**
     * 将已检查的草稿与它实际引用的证据放在同一份快照中。
     *
     * @param offerId 商品标识
     * @param skuId 规格标识
     * @param skuName 规格名称
     * @param reasoningModel 原始规划模型
     * @param checked 结构和来源已检查的草稿
     * @param usableFacts 可选事实索引
     * @return 下游实际执行的套图计划
     */
    private ProductImagePlan assemble(String offerId, String skuId, String skuName, String reasoningModel,
                                      PlanDraft checked, Map<String, ProductFact> usableFacts) {
        Map<String, ProductFact> referenced = new LinkedHashMap<>();
        for (ImagePlan image : checked.images()) {
            for (PlanCopy copy : image.copy()) {
                referenced.putIfAbsent(copy.factId(), usableFacts.get(copy.factId()));
            }
        }
        return new ProductImagePlan(offerId, skuId, skuName, reasoningModel, checked.images(),
                checked.omissions(), List.copyOf(referenced.values()));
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

    /** 供模型核对选款、共用图和商品文字的输入。 */
    private record PlanningInput(
            String skuId, // 当前规格编号
            String skuName, // 当前规格全名
            List<ProductFact> facts, // 含对象、原文与图内位置的事实
            List<String> materialIds, // 已保存的规格图和共用素材
            List<ProductFact> unresolved // 缺失或冲突项，只供理解缺口，不能引用其 ID
    ) {
    }
}
