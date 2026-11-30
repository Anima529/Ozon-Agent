package com.ozonagent.product.service;

import com.ozonagent.product.model.Product;
import com.ozonagent.product.model.ProductImageSource;
import com.ozonagent.product.model.ProductSnapshot;
import com.ozonagent.product.model.Sku;
import com.ozonagent.product.model.SkuAsset;
import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.product.model.SkuMaterialBundle;
import com.ozonagent.storage.ImportStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** 按 SKU 保存素材清单，并在同一次导入中复用页面候选图。 */
@Service
public class SkuMaterialBundleService {
    private final ImportStore store;
    private final ProductImportService parser;
    private final SkuAssetService assets;
    private final ObjectMapper mapper;

    /**
     * 装配素材筛选、图片落盘和清单读写所需的组件。
     *
     * @param store 导入快照存储
     * @param parser 采集文件解析服务
     * @param assets 已有规格图下载与核验服务
     * @param mapper 素材清单读写工具
     */
    public SkuMaterialBundleService(ImportStore store, ProductImportService parser,
                                    SkuAssetService assets, ObjectMapper mapper) {
        this.store = store;
        this.parser = parser;
        this.assets = assets;
        this.mapper = mapper;
    }

    /**
     * 准备当前规格的原图和待核对候选。已保存的图片会复用，单图失败记录在清单中。
     *
     * @param importId 已导入快照的标识
     * @param skuId 用户选定的规格
     * @return 含原图及候选获取结果的素材包
     * @throws IOException 读取快照或发布素材文件失败
     */
    public synchronized SkuMaterialBundle prepare(UUID importId, String skuId) throws IOException {
        // 1. 确认规格属于导入快照，再进行任何下载。
        Path imported = store.directory(importId).resolve("source.json");
        if (!Files.isRegularFile(imported)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "导入记录不存在。");
        }
        ProductSnapshot snapshot = parser.parseSnapshot(Files.readAllBytes(imported));
        Product product = snapshot.product();
        int index = skuIndex(product.skus(), skuId);

        // 2. 先准备规格原图，再筛选页面图。同一素材的缩略图及原图视为一张。
        SkuMaterial original = prepareOriginal(importId, product.skus().get(index), index);
        Set<String> seen = new HashSet<>();
        for (Sku sku : product.skus()) {
            if (sku.imageUrl() != null) {
                seen.add(imageIdentity(sku.imageUrl()));
            }
        }
        List<SkuMaterial> candidates = new ArrayList<>();
        for (ProductImageSource source : snapshot.pageImages()) {
            String url = source.downloadUrl() == null ? source.collectedUrl() : source.downloadUrl();
            if (seen.add(imageIdentity(url))) {
                candidates.add(prepareCandidate(importId, product.offerId(), source));
            }
        }

        // 3. 原子发布本轮清单，浏览器刷新时可以直接读取上次完整结果。
        SkuMaterialBundle bundle = new SkuMaterialBundle(product.offerId(), skuId, original, List.copyOf(candidates));
        Path manifest = manifestPath(importId, skuId);
        Files.createDirectories(manifest.getParent());
        Path staging = Files.createTempFile(manifest.getParent(), "materials-", ".tmp");
        try {
            mapper.writeValue(staging.toFile(), bundle);
            Files.move(staging, manifest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(staging);
        }
        return bundle;
    }

    /**
     * 读取指定规格上次发布的素材清单。
     *
     * @param importId 导入标识
     * @param skuId 规格标识
     * @return 本地素材清单，尚未准备时返回 HTTP 404
     * @throws IOException 清单读取失败
     */
    public SkuMaterialBundle read(UUID importId, String skuId) throws IOException {
        Path manifest = manifestPath(importId, skuId);
        if (!Files.isRegularFile(manifest)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "规格素材包尚未准备。");
        }
        return mapper.readValue(manifest.toFile(), SkuMaterialBundle.class);
    }

    /**
     * 在原始规格顺序中定位用户选择，保留来源字段下标。
     *
     * @param skus 采集到的可选规格
     * @param skuId 用户选定的规格标识
     * @return 规格的原始列表下标
     */
    private int skuIndex(List<Sku> skus, String skuId) {
        for (int index = 0; index < skus.size(); index++) {
            if (skus.get(index).skuId().equals(skuId)) {
                return index;
            }
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前商品没有该 SKU。");
    }

    /**
     * 复用已有单规格图下载入口，将上游失败留在素材包中供重试。
     *
     * @param importId 导入标识
     * @param sku 选定规格
     * @param index 规格在原始列表中的下标
     * @return 规格原图及获取结果
     * @throws IOException 本地资料无法读取或保存
     */
    private SkuMaterial prepareOriginal(UUID importId, Sku sku, int index) throws IOException {
        ProductImageSource source = SkuAssetService.originalSource(sku, index);
        try {
            return new SkuMaterial("sku", source, assets.prepare(importId, sku.skuId()), null);
        } catch (ResponseStatusException error) {
            return new SkuMaterial("sku", source, null, error.getReason());
        }
    }

    /**
     * 保存单张候选图。图片由本次导入共享，商品款式归属继续保留待核对。
     *
     * @param importId 导入标识
     * @param offerId 商品编号
     * @param source 页面图片的采集位置和地址
     * @return 候选图的本地记录或失败说明
     * @throws IOException 本地资料无法保存
     */
    private SkuMaterial prepareCandidate(UUID importId, String offerId, ProductImageSource source) throws IOException {
        String id = source.field().replace("[", "-").replace("]", "");
        try {
            SkuAsset asset = assets.saveImage(candidateDirectory(importId, id), offerId, null, source);
            return new SkuMaterial(id, source, asset, null);
        } catch (ResponseStatusException error) {
            return new SkuMaterial(id, source, null, error.getReason());
        }
    }

    /**
     * 将已知 1688 图片库链接按主机和原图路径比较，参数只保留在下载地址中。
     *
     * @param url 还原后的下载地址，或无效时的采集文本
     * @return 用于排除已知规格图和去重的标识
     */
    private String imageIdentity(String url) {
        try {
            URI uri = URI.create(url);
            if ("cbu01.alicdn.com".equalsIgnoreCase(uri.getHost()) && uri.getRawPath().startsWith("/img/ibank/")) {
                return uri.getHost().toLowerCase(Locale.ROOT) + uri.getRawPath();
            }
        } catch (IllegalArgumentException ignored) {
            // 保留无效采集文本供诊断。该地址会在准备阶段被标记为失败。
        }
        return url;
    }

    /**
     * 定位素材包中的候选图片文件，只有该包中已获取的项才可读取。
     *
     * @param importId 导入标识
     * @param material 已从该包查到的候选项
     * @return 已落盘候选图片的路径
     */
    public Path candidateFile(UUID importId, SkuMaterial material) {
        return candidateDirectory(importId, material.id()).resolve("image");
    }

    /**
     * 按采集字段下标定位同一次导入共享的页面图片。
     *
     * @param importId 导入标识
     * @param id 由原始字段和下标组成的候选图标识
     * @return 本地候选图目录
     */
    private Path candidateDirectory(UUID importId, String id) {
        return store.directory(importId).resolve("page-assets").resolve(id);
    }

    /**
     * 使用原有规格素材的目录标识，在同次导入中为该规格定位素材包清单。
     *
     * @param importId 导入标识
     * @param skuId 规格标识
     * @return 上次发布的素材包清单路径
     */
    private Path manifestPath(UUID importId, String skuId) {
        Path skuKey = assets.assetDirectory(importId, skuId).getFileName();
        return store.directory(importId).resolve("material-bundles").resolve(skuKey).resolve("manifest.json");
    }
}
