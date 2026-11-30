package com.ozonagent.product.controller;

import com.ozonagent.product.model.SkuAsset;
import com.ozonagent.product.service.SkuAssetService;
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
@RequestMapping("/api/imports/{importId}/skus/{skuId}/asset")
public class SkuAssetController {
    private final SkuAssetService service;

    /**
     * 接收工作台的规格图请求，将素材准备和查询交给同一个服务。
     *
     * @param service 规格图下载和来源核验服务
     */
    public SkuAssetController(SkuAssetService service) {
        this.service = service;
    }

    /**
     * 为选定 SKU 准备本地原图。首次请求下载并核验图片，重复请求复用同次导入的已保存结果。
     *
     * @param importId 已保存的导入 ID
     * @param skuId 用户点选的 SKU
     * @return 本地原图的来源及像素尺寸
     * @throws IOException 本地存储失败
     */
    @PostMapping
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
    @GetMapping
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
