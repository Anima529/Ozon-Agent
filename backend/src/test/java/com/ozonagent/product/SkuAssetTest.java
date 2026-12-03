package com.ozonagent.product;

import com.ozonagent.product.model.SkuAsset;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuImageDownloader;
import com.ozonagent.storage.ImportStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SkuAssetTest {
    @TempDir
    Path runs;

    /**
     * 用真实采集快照验证选款、失败后的重试与落盘后的复用。
     * @throws Exception 读取样本、构造图片或写入快照失败
     */
    @Test
    void publishesOnlyDecodedImagesAndReusesTheSelectedSku() throws Exception {
        ImportStore store = new ImportStore(runs.toString());
        ObjectMapper mapper = new ObjectMapper();
        ProductImportService parser = new ProductImportService(mapper);
        byte[] source = Files.readAllBytes(Path.of("../samples/outputs/1032151443349-6048243073245/input/product.json"));
        UUID importId = store.save(source);
        String skuId = "6048243073245";
        String url = mapper.readTree(source).get("skuList").get(3).get("_skuImage").asString();
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(31, 17, BufferedImage.TYPE_INT_RGB), "png", png);
        java.util.concurrent.atomic.AtomicInteger downloads = new java.util.concurrent.atomic.AtomicInteger();
        SkuImageDownloader downloader = new SkuImageDownloader() {
            /**
             * 模拟 CDN 首次返回损坏内容、再次请求返回可解码图片。
             * @param address 本次请求的规格图链接
             * @return 用于核验恢复行为的测试字节
             */
            @Override
            public byte[] download(String address) {
                assertEquals(url, address);
                if (downloads.incrementAndGet() == 1) {
                    return new byte[]{0};
                }
                return png.toByteArray();
            }
        };
        SkuAssetService service = new SkuAssetService(store, parser, downloader, mapper);

        assertThrows(ResponseStatusException.class, () -> service.prepare(importId, "unknown"));
        assertEquals(0, downloads.get());
        assertThrows(ResponseStatusException.class, () -> service.prepare(importId, skuId));
        assertFalse(Files.exists(service.assetDirectory(importId, skuId)));

        SkuAsset asset = service.prepare(importId, skuId);
        assertEquals("skuList[3]._skuImage", asset.sourceField());
        assertEquals(skuId, asset.skuId());
        assertEquals(31, asset.width());
        assertEquals(17, asset.height());
        assertEquals(asset, service.prepare(importId, skuId));
        assertArrayEquals(png.toByteArray(), Files.readAllBytes(service.assetDirectory(importId, skuId).resolve("image")));
        assertEquals(2, downloads.get());
    }
}
