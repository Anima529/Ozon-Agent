package com.ozonagent.storage;

import com.ozonagent.planning.dto.PlanEditorState;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.planning.model.ProductImagePlan;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import com.ozonagent.product.service.SkuAssetService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** 保存与加载当前 SKU 最近一次通过校验的套图计划。 */
@Component
public class ImagePlanStore {
    private final ImportStore imports;
    private final SkuAssetService assets;
    private final ObjectMapper mapper;

    /**
     * 复用导入目录及已有 SKU 目录标识，保持事实报告和套图计划对应。
     *
     * @param imports 原始商品导入目录
     * @param assets SKU 本地素材服务
     * @param mapper 计划 JSON 序列化器
     */
    public ImagePlanStore(ImportStore imports, SkuAssetService assets, ObjectMapper mapper) {
        this.imports = imports;
        this.assets = assets;
        this.mapper = mapper;
    }

    /**
     * 读取现有计划，供重新选中当前 SKU 时恢复显示。
     *
     * @param importId 商品导入 ID
     * @param skuId 当前规格 ID
     * @return 最近一次保存的计划，尚未生成时返回 HTTP 404
     * @throws IOException 本地计划读取失败
     */
    public ProductImagePlan read(UUID importId, String skuId) throws IOException {
        return editor(importId, skuId).plan();
    }

    /**
     * 读取同一次原子写入的有效计划和编辑信息；老版本文件可用已引用的素材与事实编辑。
     *
     * @param importId 商品导入标识
     * @param skuId 当前规格
     * @return 计划、可选来源和编辑版本
     * @throws IOException 读取文件失败
     */
    public PlanEditorState editor(UUID importId, String skuId) throws IOException {
        Path file = path(importId, skuId);
        if (!Files.isRegularFile(file)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "该规格尚未生成套图计划。");
        }
        byte[] bytes = Files.readAllBytes(file);
        ObjectNode document = (ObjectNode) mapper.readTree(bytes);
        JsonNode metadata = document.get("_editor");
        document.remove("_editor");
        ProductImagePlan plan = mapper.treeToValue(document, ProductImagePlan.class);
        if (!skuId.equals(plan.skuId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "计划与当前规格不一致。");
        }
        if (metadata == null) {
            String revision = UUID.nameUUIDFromBytes(bytes).toString();
            return new PlanEditorState(revision, plan, null, plan.facts(),
                    plan.images().stream().map(ImagePlan::materialId).distinct().toList(), Map.of());
        }
        StoredEditor stored = mapper.treeToValue(metadata, StoredEditor.class);
        return new PlanEditorState(stored.revision(), plan, stored.original(), stored.facts(), stored.materials(),
                stored.imageVersions() == null ? Map.of() : stored.imageVersions());
    }

    /**
     * 读取开始规划时的版本，用于检测模型运行期间的人工修改。
     *
     * @param importId 商品导入标识
     * @param skuId 当前规格
     * @return 文件存在时的编辑版本，首次生成时为空
     * @throws IOException 读取文件失败
     */
    public String revision(UUID importId, String skuId) throws IOException {
        return Files.isRegularFile(path(importId, skuId)) ? editor(importId, skuId).revision() : null;
    }

    /**
     * 保存一份独立生成的模型计划，并以其实际引用作为可选素材与事实。
     *
     * @param importId 商品导入标识
     * @param plan 模型生成的计划
     * @throws IOException 写入文件失败
     */
    public synchronized void save(UUID importId, ProductImagePlan plan) throws IOException {
        publish(importId, revision(importId, plan.skuId()), plan, null, plan.facts(),
                plan.images().stream().map(ImagePlan::materialId).distinct().toList());
    }

    /**
     * 在检查版本后一次发布有效计划、原稿和来源，避免并发覆盖或只保存了一半。
     *
     * @param importId 商品导入标识
     * @param expectedRevision 操作开始时的版本，首次生成时为空
     * @param plan 生效的套图计划
     * @param original 人工修改前的原稿，生成和恢复时为空
     * @param facts 规划时可用的事实
     * @param materials 规划时可用的素材
     * @return 新的编辑状态
     * @throws IOException 写入文件失败
     */
    public synchronized PlanEditorState publish(UUID importId, String expectedRevision, ProductImagePlan plan,
                                                ProductImagePlan original, List<ProductFact> facts,
                                                List<String> materials) throws IOException {
        return write(importId, expectedRevision, plan, original, facts, materials, Map.of());
    }

    /**
     * 发布单图修改。其他图沿用原产物目录，使已完成的图片和进行中的操作继续可用。
     *
     * @param importId 商品导入标识
     * @param previous 本次编辑读取的状态
     * @param changed 修改后的有效计划
     * @param original 本轮模型原稿
     * @param imageId 已修改或还原的图片编号
     * @return 保存后的计划及编辑状态
     * @throws IOException 本地记录读写失败
     */
    public synchronized PlanEditorState publishImageEdit(UUID importId, PlanEditorState previous,
                                                        ProductImagePlan changed, ProductImagePlan original,
                                                        String imageId) throws IOException {
        String beforeVersion = ImageRenderStore.digest(mapper.writeValueAsBytes(previous.plan()));
        Map<String, String> versions = new LinkedHashMap<>(previous.imageVersions());
        for (ImagePlan image : changed.images()) {
            if (!image.imageId().equals(imageId)) {
                versions.putIfAbsent(image.imageId(), beforeVersion);
            } else if (original.images().contains(image)) {
                versions.put(imageId, ImageRenderStore.digest(mapper.writeValueAsBytes(original)));
            } else {
                versions.remove(imageId);
            }
        }
        return write(importId, previous.revision(), changed, original.equals(changed) ? null : original,
                previous.availableFacts(), previous.materialIds(), versions);
    }

    /**
     * 在调用方已持锁时核对编辑版本并原子发布计划及单图产物索引。
     *
     * @param importId 商品导入标识
     * @param expectedRevision 操作开始时的版本
     * @param plan 有效的套图计划
     * @param original 已编辑计划对应的模型原稿
     * @param facts 可用事实快照
     * @param materials 可选本地素材
     * @param imageVersions 需要沿用的单图历史产物版本
     * @return 已保存的状态
     * @throws IOException 本地记录读写失败
     */
    private PlanEditorState write(UUID importId, String expectedRevision, ProductImagePlan plan,
                                  ProductImagePlan original, List<ProductFact> facts, List<String> materials,
                                  Map<String, String> imageVersions) throws IOException {
        if (!Objects.equals(expectedRevision, revision(importId, plan.skuId()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "套图计划已变更，请重新载入最新计划。");
        }
        Path file = path(importId, plan.skuId());
        Files.createDirectories(file.getParent());
        String revision = UUID.randomUUID().toString();
        ObjectNode document = mapper.valueToTree(plan);
        document.set("_editor", mapper.valueToTree(new StoredEditor(revision, original, facts, materials, imageVersions)));
        Path staging = Files.createTempFile(file.getParent(), "plan-", ".tmp");
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(staging.toFile(), document);
            Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging);
        }
        return new PlanEditorState(revision, plan, original, facts, materials, imageVersions);
    }

    /** 与有效计划同文件写入的编辑记录，不参与生图版本摘要。 */
    private record StoredEditor(
            String revision, // 本次写入版本
            ProductImagePlan original, // 人工修改前的原稿
            List<ProductFact> facts, // 可用事实快照
            List<String> materials, // 可用素材编号
            Map<String, String> imageVersions // 单图历史产物目录，旧文件中为空
    ) {
    }

    /**
     * 根据导入和 SKU 计算套图计划的存储位置。
     *
     * @param importId 商品导入 ID
     * @param skuId 当前规格 ID
     * @return 当前规格的 plan.json 路径
     */
    private Path path(UUID importId, String skuId) {
        Path skuKey = assets.assetDirectory(importId, skuId).getFileName();
        return imports.directory(importId).resolve("planning").resolve(skuKey).resolve("plan.json");
    }
}
