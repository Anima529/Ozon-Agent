package com.ozonagent.product.controller;

import com.ozonagent.product.dto.ProductImportResponse;
import com.ozonagent.product.model.Product;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.storage.ImportStore;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/** 接收链接采集器返回的商品 JSON，并返回摘要和可选择的规格。 */
@RestController
@RequestMapping("/api/imports")
public class ProductImportController {
    private static final int MAX_SNAPSHOT_BYTES = 1024 * 1024;
    private final ProductImportService service;
    private final ImportStore store;

    /**
     * 注入采集数据解析与快照存储组件。
     *
     * @param service 校验采集数据并提取商品摘要的服务
     * @param store 按导入 ID 保存原始 JSON 的存储组件
     */
    public ProductImportController(ProductImportService service, ImportStore store) {
        this.service = service;
        this.store = store;
    }

    /**
     * 读取并校验链接采集快照，保存完整 JSON 后返回可选规格。按实际字节限制请求大小。
     *
     * @param body 商品 JSON 请求体
     * @return 导入 ID 及供选款的商品摘要
     * @throws IOException 读取请求或保存快照失败时抛出
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ProductImportResponse importProduct(InputStream body) throws IOException {
        byte[] source = body.readNBytes(MAX_SNAPSHOT_BYTES + 1);
        if (source.length > MAX_SNAPSHOT_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "商品采集 JSON 超过 1 MiB。");
        }
        Product product = service.parse(source);
        return new ProductImportResponse(store.save(source), product);
    }

    /**
     * 将采集字段校验失败原因返回给工作台。
     *
     * @param error 解析或校验采集快照时产生的异常
     * @return 含有 message 字段的错误响应，供页面提示修正原因
     */
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidExport(IllegalArgumentException error) {
        return Map.of("message", error.getMessage());
    }
}
