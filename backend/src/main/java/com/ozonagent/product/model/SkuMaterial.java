package com.ozonagent.product.model;

/**
 * 一张图片的来源及获取结果。
 *
 * @param id 素材包内的标识，candidate 素材由原始字段位置生成
 * @param source 采集字段、采集链接与下载地址
 * @param asset 成功落盘的图片记录，失败时为空
 * @param error 缺图、下载或解码失败时的原因，成功时为空
 */
public record SkuMaterial(
        String id,
        ProductImageSource source,
        SkuAsset asset,
        String error
) {
}
