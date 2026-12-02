package com.ozonagent.analysis;

import com.ozonagent.analysis.model.ImageObservation;
import com.ozonagent.analysis.model.ProductAnalysis;
import com.ozonagent.analysis.model.VisionBatchResult;
import com.ozonagent.analysis.model.VisionImage;
import com.ozonagent.analysis.service.ProductVisionBatches;
import com.ozonagent.analysis.service.ProductVisionClient;
import com.ozonagent.product.model.ProductImageSource;
import com.ozonagent.product.model.SkuAsset;
import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.reasoning.NervGateReasoningClient;
import com.ozonagent.storage.VisionImageCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ProductVisionBatchesTest {
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 验证 25 张图分三批并行处理、单批失败后复用其他两批保存的观察。同一图片可换编号复用，内容或模型变化会重新识别。
     *
     * @param runs 用于保存和重启加载缓存的测试目录
     * @throws IOException 测试素材或缓存读写失败
     */
    @Test
    void partitionsAndResumesWithContentScopedCache(@TempDir Path runs) throws IOException {
        List<VisionImage> images = sampleImages(runs, 25);
        StubVision vision = new StubVision(mapper, "model-a", true);
        ProductVisionBatches initial = new ProductVisionBatches(
                vision, new VisionImageCache(runs.toString(), mapper), mapper, 12, 2
        );
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> initial.analyze(images));
        assertTrue(failure.getReason().contains("2/3"));
        assertEquals(List.of(1, 12, 12), vision.calls.stream().sorted().toList());

        StubVision restarted = new StubVision(mapper, "model-a", false);
        ProductVisionBatches service = new ProductVisionBatches(
                restarted, new VisionImageCache(runs.toString(), mapper), mapper, 12, 2
        );
        VisionBatchResult complete = service.analyze(images);
        assertEquals(List.of(12), restarted.calls);
        assertEquals(13, complete.reusedAssetIds().size());
        assertEquals(1, complete.batchCount());
        assertEquals(0, complete.omittedCount());
        assertEquals(images.stream().map(image -> image.material().id()).toList(), complete.analyzedAssetIds());
        assertEquals(25, complete.findings().size());

        restarted.calls.clear();
        assertEquals(25, service.analyze(images).reusedAssetIds().size());
        assertTrue(restarted.calls.isEmpty());

        Files.write(images.getLast().file(), new byte[]{99});
        assertEquals(24, service.analyze(images).reusedAssetIds().size());
        assertEquals(List.of(1), restarted.calls);

        restarted.calls.clear();
        VisionImage shared = images.get(1);
        SkuMaterial alias = new SkuMaterial("images-9", shared.material().source(), shared.material().asset(), null);
        VisionImage renamed = new VisionImage(alias, shared.file());
        VisionImage original = images.getFirst();
        Path otherOriginal = Files.write(runs.resolve("other-sku.jpg"), new byte[]{101});
        VisionImage anotherSku = new VisionImage(original.material(), otherOriginal);
        VisionBatchResult mixed = service.analyze(List.of(anotherSku, renamed, shared));
        assertEquals(List.of("images-9", "detailImages-0"), mixed.reusedAssetIds());
        assertEquals(List.of("sku", "images-9", "detailImages-0"), mixed.analyzedAssetIds());
        assertEquals("images-9", mixed.findings().get(1).assetId());
        assertEquals(mixed.findings().get(1).observation(), mixed.findings().get(2).observation());
        assertEquals(List.of(1), restarted.calls);

        StubVision otherModel = new StubVision(mapper, "model-b", false);
        ProductVisionBatches switched = new ProductVisionBatches(
                otherModel, new VisionImageCache(runs.toString(), mapper), mapper, 4, 2
        );
        assertTrue(switched.analyze(images).reusedAssetIds().isEmpty());
        assertEquals(List.of(1, 4, 4, 4, 4, 4, 4), otherModel.calls.stream().sorted().toList());
    }

    /**
     * 并发设为 1 时，验证第一批结果在请求第二批之前发布，进度快照与实际模型调用一一对应。
     *
     * @param runs 用于图片和缓存的临时目录
     * @throws IOException 创建测试素材或缓存失败
     */
    @Test
    void publishesEachCompletedBatchBeforeStartingTheNext(@TempDir Path runs) throws IOException {
        StubVision vision = new StubVision(mapper, "model-a", false);
        ProductImageSource source = new ProductImageSource("source", null, null);
        SkuAsset asset = new SkuAsset("offer", null, "source", null, null, 10, 10, "image/jpeg", null);
        Path primaryPath = Files.write(runs.resolve("primary.jpg"), new byte[]{1});
        Path candidatePath = Files.write(runs.resolve("candidate.jpg"), new byte[]{2});
        VisionImage primary = new VisionImage(new SkuMaterial("sku", source, asset, null), primaryPath);
        VisionImage candidate = new VisionImage(new SkuMaterial("detailImages-0", source, asset, null), candidatePath);
        ProductVisionBatches batches = new ProductVisionBatches(
                vision, new VisionImageCache(runs.toString(), mapper), mapper, 1, 1
        );
        List<List<String>> published = new ArrayList<>();
        VisionBatchResult result = batches.analyze(List.of(primary, candidate), progress -> {
            assertEquals(published.size(), vision.calls.size());
            published.add(progress.analyzedAssetIds());
        });
        assertEquals(List.of(1, 1), vision.calls);
        assertEquals(List.of(List.of(), List.of("sku"), List.of("sku", "detailImages-0")), published);
        assertEquals(2, result.totalImageCount());
        assertEquals(2, result.batchCount());
    }

    /**
     * 第一批故意等待，第二批先返回并补位。后三批的进度可见后才允许第一批结束。
     *
     * @param runs 素材与缓存的临时目录
     * @throws IOException 读取本地图片或缓存失败
     */
    @Test
    void streamsFastBatchesWhileFirstIsRunning(@TempDir Path runs) throws IOException {
        List<VisionImage> images = sampleImages(runs, 4);
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        StubVision vision = new StubVision(mapper, "parallel", false) {
            /**
             * 保持规格原图的请求在途，同时记录其他批次进入或离开的情况。
             *
             * @param batch 本批仅含一张图片
             * @return 本批对应的图片观察
             */
            @Override
            public List<List<ImageObservation>> analyze(List<VisionImage> batch) {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                try {
                    if ("sku".equals(batch.getFirst().material().id())) {
                        firstStarted.countDown();
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                    } else {
                        assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
                    }
                    return super.analyze(batch);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                } finally {
                    active.decrementAndGet();
                }
            }
        };
        ProductVisionBatches batches = new ProductVisionBatches(
                vision, new VisionImageCache(runs.toString(), mapper), mapper, 1, 2
        );
        List<List<String>> published = new ArrayList<>();
        VisionBatchResult result = batches.analyze(images, progress -> {
            published.add(progress.analyzedAssetIds());
            if (progress.batchCount() == 3) {
                releaseFirst.countDown();
            }
        });

        assertEquals(2, peak.get());
        assertEquals(List.of("detailImages-0", "detailImages-1", "detailImages-2"), published.get(3));
        assertEquals(List.of("sku", "detailImages-0", "detailImages-1", "detailImages-2"), result.analyzedAssetIds());
        assertEquals(4, result.batchCount());
    }

    /**
     * 写入字节内容各不相同的素材，按规格原图、连续详情图排列。
     *
     * @param runs 测试素材目录
     * @param count 要写入的素材数量
     * @return 包含原图和详情图的素材列表
     * @throws IOException 素材写入失败
     */
    private List<VisionImage> sampleImages(Path runs, int count) throws IOException {
        List<VisionImage> images = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String id = index == 0 ? "sku" : "detailImages-" + (index - 1);
            Path file = Files.write(runs.resolve(id + ".jpg"), new byte[]{(byte) index});
            String field = index == 0 ? "skuList[0]._skuImage" : "detailImages[" + (index - 1) + "]";
            ProductImageSource source = new ProductImageSource(field, null, null);
            SkuAsset asset = new SkuAsset("offer", null, field, null, null, 10, 10, "image/jpeg", null);
            images.add(new VisionImage(new SkuMaterial(id, source, asset, null), file));
        }
        return images;
    }

    /** 验证只有一次视觉调用的旧报告仍能读取并显示原有覆盖数。 */
    @Test
    void readsOldReportWithoutBatchMetadata() {
        String old = """
                {
                  "offerId":"offer","skuId":"one","skuName":"单钳",
                  "reasoningModel":"legacy","analyzedAssetIds":["sku"],
                  "omittedImageCount":13,"facts":[]
                }
                """;
        ProductAnalysis read = mapper.readValue(old, ProductAnalysis.class);
        assertEquals(List.of("sku"), read.analyzedAssetIds());
        assertEquals(13, read.omittedImageCount());
        assertNull(read.visionBatchCount());
        assertNull(read.reusedVisionAssetIds());
    }

    private static class StubVision extends ProductVisionClient {
        private final String model;
        private final boolean failSecond;
        private final List<Integer> calls = new CopyOnWriteArrayList<>();

        /**
         * 构造可控的模型替身。需要时仅在第二批模拟一次服务失败。
         *
         * @param mapper 测试用 JSON 序列化器
         * @param model 缓存区分用的模型 ID
         * @param failSecond 是否模拟第二批失败
         * @throws IOException 提示词资源不可读
         */
        private StubVision(ObjectMapper mapper, String model, boolean failSecond) throws IOException {
            super(mapper, new NervGateReasoningClient("", "", model, 5));
            this.model = model;
            this.failSecond = failSecond;
        }

        /**
         * 让批次服务识别本次替身模拟的模型。
         *
         * @return 本次替身的模型 ID
         */
        @Override
        public String configuredModel() {
            return model;
        }

        /**
         * 记录每次收到的图片数量，按设置模拟上游故障或返回可追溯的观察。
         *
         * @param images 当前批的素材
         * @return 按图片顺序排列的示例观察
         */
        @Override
        public List<List<ImageObservation>> analyze(List<VisionImage> images) {
            calls.add(images.size());
            if (failSecond && "detailImages-11".equals(images.getFirst().material().id())) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模拟第二批暂时失败。");
            }
            ImageObservation observation = new ImageObservation("颜色", "蓝色", null, "手柄", "蓝色握把", "下部");
            return Collections.nCopies(images.size(), List.of(observation));
        }
    }
}
