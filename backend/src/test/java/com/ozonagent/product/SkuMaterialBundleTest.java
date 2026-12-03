package com.ozonagent.product;

import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.product.model.SkuMaterialBundle;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuImageDownloader;
import com.ozonagent.product.service.SkuMaterialBundleService;
import com.ozonagent.storage.ImportStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SkuMaterialBundleTest {
    /**
     * 用真实采集结构验证两款隔离、失败重试和候选跨 SKU 复用。
     *
     * @param runs 测试专用的运行目录
     * @throws IOException 创建测试素材或读写快照失败
     */
    @Test
    void filtersOtherSkuImagesAndRetriesOnlyMissingFiles(@TempDir Path runs) throws IOException {
        String blueShark = "6048243073245";
        String grayShark = "6048243073244";
        byte[] source = Files.readAllBytes(Path.of("../samples/outputs/1032151443349-6048243073245/input/product.json"));
        ImportStore store = new ImportStore(runs.toString());
        UUID importId = store.save(source);
        ObjectMapper mapper = new ObjectMapper();
        ProductImportService parser = new ProductImportService(mapper);
        String retryUrl = mapper.readTree(source).get("detailImages").get(10).asString();

        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(31, 17, BufferedImage.TYPE_INT_RGB), "png", png);
        Map<String, Integer> downloads = new HashMap<>();
        SkuImageDownloader downloader = new SkuImageDownloader() {
            /**
             * 记录请求并让指定详情图首次下载失败。其他请求返回有效 PNG。
             *
             * @param address 本次请求的图片地址
             * @return 用于核验准备流程的图片字节
             * @throws IOException 模拟单个上游请求失败
             */
            @Override
            public byte[] download(String address) throws IOException {
                int attempts = downloads.merge(address, 1, Integer::sum);
                if (retryUrl.equals(address) && attempts == 1) {
                    throw new IOException("测试详情图下载失败");
                }
                return png.toByteArray();
            }
        };
        SkuAssetService assets = new SkuAssetService(store, parser, downloader, mapper);
        SkuMaterialBundleService bundles = new SkuMaterialBundleService(store, parser, assets, mapper);

        assertThrows(ResponseStatusException.class, () -> bundles.prepare(importId, "unknown"));
        assertTrue(downloads.isEmpty());
        SkuMaterialBundle first = bundles.prepare(importId, blueShark);
        assertEquals(blueShark, first.original().asset().skuId());
        assertEquals(16, first.candidates().size());
        assertNull(first.candidates().getLast().asset());
        assertTrue(first.candidates().getLast().error().contains("测试详情图下载失败"));
        assertEquals(first, bundles.read(importId, blueShark));

        SkuMaterialBundle retried = bundles.prepare(importId, blueShark);
        SkuMaterial last = retried.candidates().getLast();
        assertEquals("detailImages[10]", last.source().field());
        assertNull(last.asset().skuId());
        assertArrayEquals(png.toByteArray(), Files.readAllBytes(bundles.candidateFile(importId, last)));

        SkuMaterialBundle second = bundles.prepare(importId, grayShark);
        assertEquals(grayShark, second.original().asset().skuId());
        assertNotEquals(first.original().source().downloadUrl(), second.original().source().downloadUrl());
        assertEquals(retried.candidates(), second.candidates());
        assertEquals(18, downloads.size());
        assertEquals(2, downloads.get(retryUrl));
        for (SkuMaterial candidate : second.candidates()) {
            assertNotEquals(first.original().source().downloadUrl(), candidate.source().downloadUrl());
            assertNotEquals(second.original().source().downloadUrl(), candidate.source().downloadUrl());
        }
    }

    /**
     * 验证同一 CDN 路径的缩略图和不同查询参数不会把其他款混进候选。
     *
     * @param runs 测试专用的运行目录
     * @throws IOException 写入输入快照或结果清单失败
     */
    @Test
    void comparesCdnImageIdentityBeforeDownloading(@TempDir Path runs) throws IOException {
        byte[] source = """
                {
                  "offerId": "1", "productName": "杯子",
                  "skuList": [
                    {"_skuId": "wreath", "name": "花环款"},
                    {"_skuId": "gift", "name": "礼盒款",
                     "_skuImage": "https://cbu01.alicdn.com/img/ibank/gift.jpg_sum.jpg"}
                  ],
                  "images": ["https://cbu01.alicdn.com/img/ibank/gift.jpg?key=preview"],
                  "detailImages": ["https://cbu01.alicdn.com/img/ibank/size.jpg_sum.jpg",
                                   "https://cbu01.alicdn.com/img/ibank/size.jpg"]
                }
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ImportStore store = new ImportStore(runs.toString());
        ObjectMapper mapper = new ObjectMapper();
        ProductImportService parser = new ProductImportService(mapper);
        SkuImageDownloader downloader = new SkuImageDownloader() {
            /**
             * 核对唯一下载的图是去重后的详情图。
             *
             * @param address 本次请求的图片地址
             * @return 故意损坏的响应，供验证失败记录
             */
            @Override
            public byte[] download(String address) {
                assertEquals("https://cbu01.alicdn.com/img/ibank/size.jpg", address);
                return new byte[]{0};
            }
        };
        SkuAssetService assets = new SkuAssetService(store, parser, downloader, mapper);
        SkuMaterialBundleService bundles = new SkuMaterialBundleService(store, parser, assets, mapper);
        SkuMaterialBundle result = bundles.prepare(store.save(source), "wreath");
        assertNull(result.original().asset());
        assertNotNull(result.original().error());
        assertEquals(List.of("detailImages-0"), result.candidates().stream().map(SkuMaterial::id).toList());
        assertNotNull(result.candidates().getFirst().error());
    }
}
