package com.ozonagent.storage;

import com.ozonagent.planning.model.ProductImagePlan;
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
        Path file = path(importId, skuId);
        if (!Files.isRegularFile(file)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "该规格尚未生成套图计划。");
        }
        return mapper.readValue(file.toFile(), ProductImagePlan.class);
    }

    /**
     * 写完一份完整计划再原子替换，失败时已有计划继续可读。
     *
     * @param importId 商品导入 ID
     * @param plan 已通过校验的当前规格计划及事实快照
     * @throws IOException 无法创建目录或发布计划
     */
    public void save(UUID importId, ProductImagePlan plan) throws IOException {
        Path file = path(importId, plan.skuId());
        Files.createDirectories(file.getParent());
        Path staging = Files.createTempFile(file.getParent(), "plan-", ".tmp");
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(staging.toFile(), plan);
            Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging);
        }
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
