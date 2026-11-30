package com.ozonagent.product.controller;

import com.ozonagent.product.model.SkuAsset;
import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.product.model.SkuMaterialBundle;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuMaterialBundleService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/** 准备并预览某次导入中选定 SKU 的本地原图。 */
@RestController
@RequestMapping("/api/imports/{importId}/skus/{skuId}")
public class SkuAssetController {
    private final SkuAssetService service;
    private final SkuMaterialBundleService bundles;

    /**
     * 接收工作台的规格图请求，将素材准备和查询交给同一个服务。
     *
     * @param service 规格图下载和来源核验服务
     * @param bundles 规格素材包的准备和读取服务
     */
    public SkuAssetController(SkuAssetService service, SkuMaterialBundleService bundles) {
        this.service = service;
        this.bundles = bundles;
    }

    /**
     * 为选定 SKU 准备本地原图。首次请求下载并核验图片，重复请求复用同次导入的已保存结果。
     *
     * @param importId 已保存的导入 ID
     * @param skuId 用户点选的 SKU
     * @return 本地原图的来源及像素尺寸
     * @throws IOException 本地存储失败
     */
    @PostMapping("/asset")
    public SkuAsset prepare(@PathVariable UUID importId, @PathVariable String skuId) throws IOException {
        return service.prepare(importId, skuId);
    }

    /**
     * 按保存时识别的媒体类型返回原图，供工作台预览；本地文件尚未生成时返回 HTTP 404。
     *
     * @param importId 已保存的导入 ID
     * @param skuId 用户点选的 SKU
     * @return 已发布的本地图片资源，供浏览器离线于 CDN 时预览
     * @throws IOException 本地图片读取失败
     */
    @GetMapping("/asset")
    public ResponseEntity<FileSystemResource> image(@PathVariable UUID importId,
                                                     @PathVariable String skuId) throws IOException {
        Path image = service.assetDirectory(importId, skuId).resolve("image");
        if (!Files.isRegularFile(image)) {
            return ResponseEntity.notFound().build();
        }
        SkuAsset asset = service.prepare(importId, skuId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(asset.contentType()))
                .body(new FileSystemResource(image));
    }

    /**
     * 下载选定规格原图及页面候选，保存可继续重试的素材清单。
     *
     * @param importId 已保存的导入 ID
     * @param skuId 用户点选的 SKU
     * @return 含每张图片获取结果的素材包
     * @throws IOException 本地快照或素材清单读写失败
     */
    @PostMapping("/material-bundle")
    public SkuMaterialBundle prepareBundle(@PathVariable UUID importId,
                                            @PathVariable String skuId) throws IOException {
        return bundles.prepare(importId, skuId);
    }

    /**
     * 返回上次保存的素材包，便于切换规格后恢复查看。
     *
     * @param importId 已保存的导入 ID
     * @param skuId 用户点选的 SKU
     * @return 对应素材包，尚未准备时返回 HTTP 404
     * @throws IOException 本地清单读取失败
     */
    @GetMapping("/material-bundle")
    public SkuMaterialBundle bundle(@PathVariable UUID importId,
                                     @PathVariable String skuId) throws IOException {
        return bundles.read(importId, skuId);
    }

    /**
     * 从指定规格素材包中定位并返回一张已保存的页面候选图。
     *
     * @param importId 已保存的导入 ID
     * @param skuId 用户点选的 SKU
     * @param materialId 清单内的候选图标识
     * @return 本地图片响应，候选缺失时返回 HTTP 404
     * @throws IOException 本地清单读取失败
     */
    @GetMapping("/material-bundle/{materialId}")
    public ResponseEntity<FileSystemResource> candidateImage(
            @PathVariable UUID importId,
            @PathVariable String skuId,
            @PathVariable String materialId
    ) throws IOException {
        SkuMaterialBundle bundle = bundles.read(importId, skuId);
        for (SkuMaterial material : bundle.candidates()) {
            if (material.id().equals(materialId) && material.asset() != null) {
                Path candidate = bundles.candidateFile(importId, material);
                if (Files.isRegularFile(candidate)) {
                    return ResponseEntity.ok()
                            .contentType(MediaType.parseMediaType(material.asset().contentType()))
                            .body(new FileSystemResource(candidate));
                }
            }
        }
        return ResponseEntity.notFound().build();
    }

    /**
     * 将素材服务的错误原因传给工作台，并沿用异常携带的 HTTP 状态码。
     *
     * @param error 选款或素材获取失败的具体原因
     * @return 含有可读提示的 HTTP 错误响应
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> assetError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode())
                .body(Map.of("message", error.getReason()));
    }
}
