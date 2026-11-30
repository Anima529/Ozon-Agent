package com.ozonagent.product.service;

import com.ozonagent.product.model.Product;
import com.ozonagent.product.model.ProductImageSource;
import com.ozonagent.product.model.Sku;
import com.ozonagent.product.model.SkuAsset;
import com.ozonagent.storage.ImportStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.UUID;

/** 从固定导入快照定位 SKU，核验图片后发布本地素材及其来源记录。 */
@Service
public class SkuAssetService {
    private final ImportStore store;
    private final ProductImportService parser;
    private final SkuImageDownloader downloader;
    private final ObjectMapper mapper;

    /**
     * 装配从采集快照定位规格、下载原图和保存来源清单所需的组件。
     *
     * @param store 原始采集快照存储
     * @param parser 复用导入时的 SKU 解析规则
     * @param downloader CDN 图片下载组件
     * @param mapper 素材清单读写工具
     */
    public SkuAssetService(ImportStore store, ProductImportService parser,
                           SkuImageDownloader downloader, ObjectMapper mapper) {
        this.store = store;
        this.parser = parser;
        this.downloader = downloader;
        this.mapper = mapper;
    }

    /**
     * 将同一规格图和来源清单作为一个目录发布。首版单实例串行准备，重复请求复用已发布结果。
     *
     * @param importId 导入快照标识
     * @param skuId 用户选择的 SKU
     * @return 带来源、尺寸和摘要的图片记录
     * @throws IOException 本地存储不可用
     */
    public synchronized SkuAsset prepare(UUID importId, String skuId) throws IOException {
        Path snapshot = store.directory(importId).resolve("source.json");
        if (!Files.isRegularFile(snapshot)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "导入记录不存在。");
        }
        Path target = assetDirectory(importId, skuId);
        if (Files.isRegularFile(target.resolve("source.json"))) {
            return mapper.readValue(target.resolve("source.json").toFile(), SkuAsset.class);
        }
        Product product = parser.parse(Files.readAllBytes(snapshot));
        for (int index = 0; index < product.skus().size(); index++) {
            Sku sku = product.skus().get(index);
            if (sku.skuId().equals(skuId)) {
                return prepareImage(product.offerId(), sku, index, target);
            }
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前商品没有该 SKU。");
    }

    /**
     * 下载并解码选定规格的原图，完整写入后发布。
     *
     * @param offerId 商品 ID
     * @param sku 选定的规格
     * @param index 规格在原始列表中的下标
     * @param target 最终素材目录
     * @return 已持久化的素材记录
     * @throws IOException 写入本地素材失败
     */
    private SkuAsset prepareImage(String offerId, Sku sku, int index, Path target) throws IOException {
        if (sku.imageUrl() == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "此 SKU 缺少有效规格图。");
        }
        return saveImage(target, offerId, sku.skuId(), originalSource(sku, index));
    }

    /**
     * 从规格记录恢复原始采集地址和实际下载地址。
     *
     * @param sku 采集器关联规格图的 SKU
     * @param index 规格在采集文件中的下标
     * @return 可追溯到规格列表的原图来源
     */
    static ProductImageSource originalSource(Sku sku, int index) {
        String collectedUrl = sku.thumbnailUrl() == null ? sku.imageUrl() : sku.thumbnailUrl();
        return new ProductImageSource("skuList[" + index + "]._skuImage", collectedUrl, sku.imageUrl());
    }

    /**
     * 将已解码的图片与来源记录一并发布，重复准备时读取已保存的记录。
     *
     * @param target 本地图片目录
     * @param offerId 商品 ID
     * @param skuId 采集器标注的规格，页面候选传 null
     * @param source 图片采集和下载信息
     * @return 已落盘的图片记录
     * @throws IOException 本地存储不可用
     */
    SkuAsset saveImage(Path target, String offerId, String skuId, ProductImageSource source) throws IOException {
        Path metadata = target.resolve("source.json");
        if (Files.isRegularFile(metadata)) {
            return mapper.readValue(metadata.toFile(), SkuAsset.class);
        }
        if (source.downloadUrl() == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "缺少有效图片地址。");
        }
        byte[] bytes;
        SkuAsset asset;
        try {
            bytes = downloader.download(source.downloadUrl());
            asset = inspect(offerId, skuId, source, bytes);
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "图片获取失败：" + error.getMessage(), error);
        }

        Files.createDirectories(target.getParent());
        Path staging = Files.createTempDirectory(target.getParent(), ".pending-");
        try {
            Files.write(staging.resolve("image"), bytes);
            mapper.writeValue(staging.resolve("source.json").toFile(), asset);
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(staging.resolve("image"));
            Files.deleteIfExists(staging.resolve("source.json"));
            Files.deleteIfExists(staging);
        }
        return asset;
    }

    /**
     * 核对文件格式、像素范围和可解码性，记录采集位置。
     *
     * @param offerId 商品 ID
     * @param skuId 采集器关联的 SKU，页面候选暂为空
     * @param source 图片来源
     * @param bytes 下载的图片原始字节
     * @return 已核验的图片元数据
     * @throws IOException 格式、尺寸或编码无效
     */
    private SkuAsset inspect(String offerId, String skuId, ProductImageSource source, byte[] bytes) throws IOException {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IOException("响应内容无法识别为图片。");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input);
                String format = reader.getFormatName().toLowerCase(java.util.Locale.ROOT);
                if (!format.equals("jpeg") && !format.equals("png")) {
                    throw new IOException("当前支持 JPEG 和 PNG 素材。");
                }
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if ((long) width * height > 24000000L) {
                    throw new IOException("图片超过 2400 万像素。");
                }
                reader.read(0);
                return new SkuAsset(
                        offerId, skuId, source.field(), source.collectedUrl(),
                        source.downloadUrl(), width, height, "image/" + format, digest(bytes)
                );
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * 在指定导入目录下，用 SKU 标识的摘要定位该规格独立的素材目录。
     *
     * @param importId 导入快照标识
     * @param skuId 规格标识
     * @return 图片和清单所在的固定目录，SKU 文本以摘要映射到文件名
     */
    public Path assetDirectory(UUID importId, String skuId) {
        return store.directory(importId).resolve("assets").resolve(digest(skuId.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 计算字节序列的 SHA-256 摘要，用于映射规格目录和校验图片内容。
     *
     * @param bytes 待计算摘要的内容
     * @return 小写十六进制 SHA-256
     */
    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
