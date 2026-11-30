package com.ozonagent.product.dto;

import com.ozonagent.product.model.Product;

import java.util.UUID;

/**
 * 导入成功后返回的工作台数据。
 *
 * @param importId 已保存的采集快照标识
 * @param product 供用户核对的商品与规格摘要
 */
public record ProductImportResponse(
        UUID importId,
        Product product
) {
}

