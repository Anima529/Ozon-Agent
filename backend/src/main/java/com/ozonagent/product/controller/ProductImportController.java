package com.ozonagent.product.controller;

import com.ozonagent.product.dto.ProductImportResponse;
import com.ozonagent.product.model.Product;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.storage.ImportStore;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;

/** 接收浏览器上传的插件导出文件，并返回摘要和可选择的规格。 */
@RestController
@RequestMapping("/api/imports")
public class ProductImportController {
    private final ProductImportService service;
    private final ImportStore store;

    /**
     * 注入采集数据解析与原文件存储组件。
     *
     * @param service 校验采集数据并提取商品摘要的服务
     * @param store 按导入 ID 保存原始文件的存储组件
     */
    public ProductImportController(ProductImportService service, ImportStore store) {
        this.service = service;
        this.store = store;
    }

    /**
     * 解析上传文件并保存原文，返回可选规格。
     *
     * @param file 表单 file 字段中的采集文件
     * @return 导入 ID 及供选款的商品摘要
     * @throws IOException 读取上传内容或保存快照失败时抛出
     */
    @PostMapping(consumes = "multipart/form-data")
    @ResponseStatus(HttpStatus.CREATED)
    public ProductImportResponse importProduct(@RequestParam("file") MultipartFile file) throws IOException {
        byte[] source = file.getBytes();
        Product product = service.parse(source);
        return new ProductImportResponse(store.save(source), product);
    }

    /**
     * 将采集字段校验失败原因返回给工作台。
     *
     * @param error 解析或校验采集文件时产生的异常
     * @return 含有 message 字段的错误响应，供页面提示修正原因
     */
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidExport(IllegalArgumentException error) {
        return Map.of("message", error.getMessage());
    }
}
