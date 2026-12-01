package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ImageObservation;
import com.ozonagent.analysis.model.ProductAnalysis;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.analysis.model.VisionBatchResult;
import com.ozonagent.analysis.model.VisionFinding;
import com.ozonagent.analysis.model.VisionImage;
import com.ozonagent.product.model.Product;
import com.ozonagent.product.model.Sku;
import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.product.model.SkuMaterialBundle;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuMaterialBundleService;
import com.ozonagent.storage.ImportStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** 对固定规格生成商品事实清单，并保留可回查的图片观察和文字证据。 */
@Service
public class ProductAnalysisService {
    private final ImportStore imports;
    private final ProductImportService parser;
    private final SkuAssetService assets;
    private final SkuMaterialBundleService bundles;
    private final SkuTextFacts textFacts;
    private final ProductVisionBatches visionBatches;
    private final ObjectMapper mapper;

    /**
     * 联接已有采集及素材模块，组合确定性文本提取和可选视觉推理。
     *
     * @param imports 导入快照存储
     * @param parser 商品与规格解析
     * @param assets 规格图的本地路径
     * @param bundles 页面候选图片的清单与本地路径
     * @param textFacts 采集原文的事实提取
     * @param visionBatches 负责分批请求并复用视觉结果的服务
     * @param mapper JSON 解析与序列化
     */
    public ProductAnalysisService(
            ImportStore imports,
            ProductImportService parser,
            SkuAssetService assets,
            SkuMaterialBundleService bundles,
            SkuTextFacts textFacts,
            ProductVisionBatches visionBatches,
            ObjectMapper mapper
    ) {
        this.imports = imports;
        this.parser = parser;
        this.assets = assets;
        this.bundles = bundles;
        this.textFacts = textFacts;
        this.visionBatches = visionBatches;
        this.mapper = mapper;
    }

    /**
     * 从原始采集取文字事实。请求视觉分析时补充有来源的待核实项，再保存完整报告。
     *
     * @param importId 已导入商品的标识
     * @param skuId 用户核对的规格标识
     * @param includeVision 是否纳入视觉观察，仅对未缓存的图片调用模型
     * @return 该规格的事实清单
     * @throws IOException 采集或报告文件读写失败
     */
    public ProductAnalysis analyze(UUID importId, String skuId, boolean includeVision) throws IOException {
        return analyze(importId, skuId, includeVision, ignored -> {});
    }

    /**
     * 分批发布供界面展示的报告快照，全部分析完成后保存最终报告。
     *
     * @param importId 已导入商品的标识
     * @param skuId 用户核对的规格标识
     * @param includeVision 是否纳入视觉观察
     * @param onProgress 用于发送已保存批次结果的回调
     * @return 最终事实清单
     * @throws IOException 采集或报告文件读写失败
     */
    public ProductAnalysis analyze(
            UUID importId, String skuId, boolean includeVision, Consumer<ProductAnalysis> onProgress
    ) throws IOException {
        Path snapshot = imports.directory(importId).resolve("source.json");
        if (!Files.isRegularFile(snapshot)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "导入记录不存在。");
        }
        byte[] original = Files.readAllBytes(snapshot);
        Product product = parser.parse(original);
        int skuIndex = findSkuIndex(product.skus(), skuId);
        List<ProductFact> facts = textFacts.extract(mapper.readTree(original), skuIndex, skuId);

        Sku sku = product.skus().get(skuIndex);
        VisionBatchResult visual = null;
        if (includeVision) {
            SkuMaterialBundle bundle = bundles.read(importId, skuId);
            List<VisionImage> saved = visionInputs(importId, bundle);
            visual = visionBatches.analyze(saved, progress ->
                    onProgress.accept(report(product.offerId(), sku, facts, progress)));
        }

        ProductAnalysis report = report(product.offerId(), sku, facts, visual);
        save(reportPath(importId, skuId), report);
        return report;
    }

    /**
     * 组合文字事实与当前可见的视觉证据，适用于进度和最终报告。
     *
     * @param offerId 采集商品标识
     * @param sku 当前选定规格
     * @param text 以采集原文为依据的事实
     * @param visual 当前批次进度，纯文字分析时为空
     * @return 独立的报告快照
     */
    private ProductAnalysis report(String offerId, Sku sku, List<ProductFact> text, VisionBatchResult visual) {
        if (visual == null) {
            return new ProductAnalysis(
                    offerId, sku.skuId(), sku.name(), null, List.of(), null, 0, 0, null, null, List.copyOf(text)
            );
        }
        List<ProductFact> facts = new ArrayList<>(text);
        appendObservations(facts, visual.findings(), sku);
        return new ProductAnalysis(
                offerId, sku.skuId(), sku.name(), visual.model(), visual.analyzedAssetIds(), visual.totalImageCount(),
                visual.omittedCount(), visual.batchCount(), null, visual.reusedAssetIds(), List.copyOf(facts)
        );
    }

    /**
     * 恢复已保存观察，并用当前规则重新提取本地原文。升级后的报告可继续复用原视觉结果。
     *
     * @param importId 导入记录标识
     * @param skuId 选定规格标识
     * @return 保留原图片观察和进度的商品理解报告
     * @throws IOException 无法读取报告文件
     */
    public ProductAnalysis read(UUID importId, String skuId) throws IOException {
        Path report = reportPath(importId, skuId);
        if (!Files.isRegularFile(report)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "该规格尚未提取商品事实。");
        }
        ProductAnalysis saved = mapper.readValue(report.toFile(), ProductAnalysis.class);
        Path snapshot = imports.directory(importId).resolve("source.json");
        if (!Files.isRegularFile(snapshot) || !skuId.equals(saved.skuId())) {
            return saved;
        }
        byte[] original = Files.readAllBytes(snapshot);
        Product product = parser.parse(original);
        int skuIndex = findSkuIndex(product.skus(), skuId);
        Sku sku = product.skus().get(skuIndex);
        Map<String, ProductFact> refreshed = new LinkedHashMap<>();
        for (ProductFact fact : textFacts.extract(mapper.readTree(original), skuIndex, skuId)) {
            refreshed.put(fact.id(), fact);
        }
        for (ProductFact fact : saved.facts()) {
            ProductFact current = refreshed.get(fact.id());
            if (current == null || preservesReviewedDimension(fact, current)) {
                refreshed.put(fact.id(), SkuVisualEvidence.qualify(fact, skuId, sku.name()));
            }
        }
        return new ProductAnalysis(saved.offerId(), skuId, sku.name(), saved.reasoningModel(), saved.analyzedAssetIds(),
                saved.totalVisionImageCount(), saved.omittedImageCount(), saved.visionBatchCount(),
                saved.reusedVisionBatchCount(), saved.reusedVisionAssetIds(), List.copyOf(refreshed.values()));
    }

    /**
     * 保留旧报告中已有出处的本体测量值，若现有原文出现冲突则采用新状态。
     *
     * @param previous 报告保存的事实
     * @param current 重新读取原文得到的对应事实
     * @return 原文仍缺该尺寸而旧报告已有已确认尺寸时为 true
     */
    private boolean preservesReviewedDimension(ProductFact previous, ProductFact current) {
        return "product-dimensions".equals(previous.id()) && previous.status() == FactStatus.CONFIRMED
                && current.status() == FactStatus.MISSING;
    }

    /**
     * 定位所选 SKU 在采集列表中的下标，以便引用正确的原始字段。
     *
     * @param skus 商品的规格列表
     * @param skuId 当前选定规格
     * @return 与原始 JSON 一致的列表下标
     */
    private int findSkuIndex(List<Sku> skus, String skuId) {
        for (int index = 0; index < skus.size(); index++) {
            if (skus.get(index).skuId().equals(skuId)) {
                return index;
            }
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前商品没有该 SKU。");
    }

    /**
     * 定位所选款原图和已保存候选。详情图保持采集顺序并优先供模型核对。
     *
     * @param importId 导入记录
     * @param bundle 当前规格的素材清单
     * @return 规格原图在前，其后为详情图和商品页图
     */
    private List<VisionImage> visionInputs(UUID importId, SkuMaterialBundle bundle) {
        Path original = assets.assetDirectory(importId, bundle.skuId()).resolve("image");
        if (bundle.original().asset() == null || !Files.isRegularFile(original)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先准备选定 SKU 的规格原图。");
        }
        List<VisionImage> details = new ArrayList<>();
        List<VisionImage> gallery = new ArrayList<>();
        details.add(new VisionImage(bundle.original(), original));
        for (SkuMaterial material : bundle.candidates()) {
            if (material.asset() == null) {
                continue;
            }
            Path file = bundles.candidateFile(importId, material);
            if (Files.isRegularFile(file)) {
                List<VisionImage> group = material.source().field().startsWith("detailImages[") ? details : gallery;
                group.add(new VisionImage(material, file));
            }
        }
        details.addAll(gallery);
        return details;
    }

    /**
     * 保留单图观察，按选定规格核对可见特征的证据资格。
     *
     * @param facts 写入当前报告的事实列表
     * @param findings 模型返回且引用已验证的观察
     * @param sku 本次分析选择的规格
     */
    private void appendObservations(List<ProductFact> facts, List<VisionFinding> findings, Sku sku) {
        Map<String, Integer> observationCounts = new HashMap<>();
        for (VisionFinding finding : findings) {
            int index = observationCounts.merge(finding.assetId(), 1, Integer::sum);
            ImageObservation observation = finding.observation();
            FactEvidence evidence = new FactEvidence(finding.assetId(), observation.excerpt(), observation.position());
            boolean skuImage = "sku".equals(finding.assetId());
            String reason = skuImage ? "规格图观察，需核对图中对象和标注。"
                    : "共用页面图观察，需核对是否适用于当前规格。";
            ProductFact fact = new ProductFact(
                    "vision-" + finding.assetId() + "-" + index, observation.attribute(), observation.value(), observation.unit(),
                    skuImage ? sku.skuId() : null, observation.subject(), FactStatus.MISSING, List.of(evidence), reason
            );
            facts.add(SkuVisualEvidence.qualify(fact, sku.skuId(), sku.name()));
        }
    }

    /**
     * 使用已有的规格文件名映射将报告与导入和 SKU 绑定。
     *
     * @param importId 导入记录标识
     * @param skuId 规格标识
     * @return 该规格的事实报告路径
     */
    private Path reportPath(UUID importId, String skuId) {
        Path skuKey = assets.assetDirectory(importId, skuId).getFileName();
        return imports.directory(importId).resolve("analysis").resolve(skuKey).resolve("facts.json");
    }

    /**
     * 先完整写入报告，再原子替换可读取的结果。
     *
     * @param path 发布后的文件路径
     * @param report 本轮分析结果
     * @throws IOException 无法创建目录或发布报告
     */
    private void save(Path path, ProductAnalysis report) throws IOException {
        Files.createDirectories(path.getParent());
        Path staging = Files.createTempFile(path.getParent(), "facts-", ".tmp");
        try {
            mapper.writeValue(staging.toFile(), report);
            Files.move(staging, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(staging);
        }
    }
}
