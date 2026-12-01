package com.ozonagent.product.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.ozonagent.product.model.Product;
import com.ozonagent.product.model.ProductImageSource;
import com.ozonagent.product.model.ProductSnapshot;
import com.ozonagent.product.model.Sku;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 从采集快照中提取可供用户核对的 SKU。规格图只取自对应的 SKU 记录。 */
@Service
public class ProductImportService {
    private final ObjectMapper mapper;

    /**
     * 使用应用配置的 JSON 映射器解析采集文件。
     *
     * @param mapper 应用提供的 Jackson 映射器
     */
    public ProductImportService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 插件导出文件的商品级字段。
     *
     * @param offerId 原始商品 ID
     * @param productName 页面商品名称
     * @param sourceUrl 采集来源链接
     * @param skuList 插件导出的规格列表
     * @param images 页面商品图地址
     * @param detailImages 页面详情图地址
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Export(
            String offerId,
            String productName,
            String sourceUrl,
            List<ExportSku> skuList,
            JsonNode images,
            JsonNode detailImages
    ) {
    }

    /**
     * 插件导出的单条规格记录。
     *
     * @param skuId 平台 SKU ID，对应 _skuId
     * @param specId 缺少平台 SKU ID 时使用的规格标识
     * @param name 规格名称
     * @param specDesc 名称缺失时用于展示的规格描述
     * @param imageUrl 对应 _skuImage 的原始图片链接
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ExportSku(
            @JsonProperty("_skuId") String skuId,
            String specId,
            String name,
            String specDesc,
            @JsonProperty("_skuImage") String imageUrl
    ) {
    }

    /**
     * 校验快照后构造工作台摘要；原始文件由存储组件完整保留。
     *
     * @param source 插件导出文件的原始 JSON 字节
     * @return 包含商品信息和按采集顺序排列的 SKU 列表的摘要
     * @throws IllegalArgumentException JSON 无法解析、必填信息缺失或 SKU 标识重复时抛出
     */
    public Product parse(byte[] source) {
        return toProduct(readExport(source));
    }

    /**
     * 从已有采集文件读取规格和候选图片，候选保留原始列表下标。
     *
     * @param source 原始采集文件的 JSON 字节
     * @return 可供素材筛选的采集快照
     */
    public ProductSnapshot parseSnapshot(byte[] source) {
        Export export = readExport(source);
        Product product = toProduct(export);
        List<ProductImageSource> pageImages = new ArrayList<>();
        collectImages(pageImages, "images", export.images());
        collectImages(pageImages, "detailImages", export.detailImages());
        return new ProductSnapshot(product, List.copyOf(pageImages));
    }

    /**
     * 读取插件结构并检查商品及规格列表所需的顶层字段。
     *
     * @param source 插件导出文件的原始字节
     * @return 通过顶层校验的采集数据
     */
    private Export readExport(byte[] source) {
        Export product;
        try {
            product = mapper.readValue(source, Export.class);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("请上传采集插件导出的有效商品 JSON。");
        }
        if (product == null || blank(product.offerId()) || blank(product.productName())) {
            throw new IllegalArgumentException("缺少商品 ID 或商品名称。");
        }
        if (product.skuList() == null || product.skuList().isEmpty()) {
            throw new IllegalArgumentException("采集文件缺少 SKU 列表。");
        }
        return product;
    }

    /**
     * 为工作台构建商品摘要，检查 SKU 标识和名称并解析规格图地址。
     *
     * @param product 已读取的插件数据
     * @return 保持采集顺序的商品和规格摘要
     */
    private Product toProduct(Export product) {
        List<Sku> skus = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (ExportSku row : product.skuList()) {
            if (row == null) {
                throw new IllegalArgumentException("SKU 记录为空。");
            }
            String id = blank(row.skuId()) ? row.specId() : row.skuId();
            String name = blank(row.name()) ? row.specDesc() : row.name();
            if (blank(id) || blank(name) || !ids.add(id)) {
                throw new IllegalArgumentException("SKU 标识重复，或缺少标识和规格名称。");
            }
            String collectedUrl = webUrl(row.imageUrl());
            String originalUrl = originalImageUrl(collectedUrl);
            String thumbnailUrl = originalUrl != null && !originalUrl.equals(collectedUrl)
                    ? collectedUrl
                    : null;
            skus.add(new Sku(id, HtmlUtils.htmlUnescape(name), originalUrl, thumbnailUrl));
        }
        return new Product(
                product.offerId(),
                product.productName(),
                webUrl(product.sourceUrl()),
                List.copyOf(skus)
        );
    }

    /**
     * 保留非空采集地址和原下标，以便查到每张图的原始输入。
     *
     * @param output 汇总图片的列表
     * @param field 原始图片数组的字段名
     * @param urls 插件采集的地址，旧文件可能没有此字段
     */
    private void collectImages(List<ProductImageSource> output, String field, JsonNode urls) {
        if (urls == null || !urls.isArray()) {
            return;
        }
        for (int index = 0; index < urls.size(); index++) {
            String collectedUrl = urls.get(index).stringValue(null);
            if (!blank(collectedUrl)) {
                String downloadUrl = originalImageUrl(webUrl(collectedUrl));
                output.add(new ProductImageSource(field + "[" + index + "]", collectedUrl, downloadUrl));
            }
        }
    }

    /**
     * 判断采集字段是否缺失或仅含空白。
     *
     * @param value 待检查的采集字段值，可为 null
     * @return 值为 null、空串或只包含空白字符时为 true
     */
    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 还原 1688 图片库 JPEG 缩略图的同素材原图地址，保留查询参数和片段。
     *
     * @param collectedUrl 已校验的采集链接，缺图时为 null
     * @return 可尝试加载的原图链接；未识别缩略图格式时沿用采集链接
     */
    private static String originalImageUrl(String collectedUrl) {
        if (collectedUrl == null) {
            return null;
        }
        URI uri = URI.create(collectedUrl);
        String path = uri.getRawPath();
        if (!"cbu01.alicdn.com".equalsIgnoreCase(uri.getHost())
                || !path.startsWith("/img/ibank/")
                || !path.endsWith(".jpg_sum.jpg")) {
            return collectedUrl;
        }
        String originalPath = path.substring(0, path.length() - "_sum.jpg".length());
        return uri.resolve(originalPath
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery())
                + (uri.getRawFragment() == null ? "" : "#" + uri.getRawFragment())).toString();
    }

    /**
     * 提取可在浏览器中打开的商品页或规格图链接。
     *
     * @param value 采集文件中的链接文本
     * @return 具有主机名的 HTTP 或 HTTPS 链接；缺失或格式无效时返回 null
     */
    private static String webUrl(String value) {
        if (blank(value)) {
            return null;
        }
        try {
            URI uri = URI.create(value);
            if (uri.getHost() != null && ("https".equalsIgnoreCase(uri.getScheme())
                    || "http".equalsIgnoreCase(uri.getScheme()))) {
                return uri.toString();
            }
        } catch (IllegalArgumentException ignored) {
            // 无效外链只影响预览，仍允许核对 SKU 名称与标识。
        }
        return null;
    }
}
