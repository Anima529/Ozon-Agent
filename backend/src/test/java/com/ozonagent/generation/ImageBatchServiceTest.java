package com.ozonagent.generation;

import com.ozonagent.generation.dto.ImageBatchUpdate;
import com.ozonagent.generation.model.GenerationView;
import com.ozonagent.generation.model.ImageBatchAction;
import com.ozonagent.generation.model.ImageRenderView;
import com.ozonagent.generation.model.RenderStatus;
import com.ozonagent.generation.service.ImageBatchService;
import com.ozonagent.generation.service.ProductGenerationService;
import com.ozonagent.quality.model.ImageReviewReport;
import com.ozonagent.quality.model.ImageReviewStatus;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用独立闸门验证所有选图都能同时开始，慢图和单图失败不阻塞其他图的质检。 */
class ImageBatchServiceTest {
    /**
     * 先阻塞全部生图，再放行其中六张进入质检，最后一张成图也能加入已有质检。
     *
     * @throws Exception 模拟接口或等待并发任务失败
     */
    @Test
    void startsAllSelectedImagesAndReviewsEachAsSoonAsReady() throws Exception {
        UUID importId = UUID.randomUUID();
        String sku = "selected";
        String version = "plan-version";
        List<ImageRenderView> images = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (int index = 1; index <= 8; index++) {
            String id = "image-" + index;
            ids.add(id);
            images.add(state(id, RenderStatus.NOT_STARTED));
        }
        ids.add("image-1");
        CountDownLatch started = new CountDownLatch(8);
        CountDownLatch releaseSlowImage = new CountDownLatch(1);
        CountDownLatch earlyReviews = new CountDownLatch(6);
        CountDownLatch allReviews = new CountDownLatch(7);
        CountDownLatch releaseReviews = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        ProductGenerationService generation = new ProductGenerationService(null, null, null, null,
                null, null, null, null) {
            /**
             * 提供本轮选择用的八图进度快照。
             *
             * @param recordId 本轮测试的导入记录
             * @param skuId 选定规格
             * @return 所有图均未开始的初始快照
             */
            @Override
            public GenerationView read(UUID recordId, String skuId) {
                return new GenerationView(version, images);
            }

            /**
             * 阻塞到八个线程都已就位，模拟一张失败和一张较慢的图。
             *
             * @param recordId 导入记录
             * @param skuId 选定规格
             * @param planVersion 工作台版本
             * @param imageId 分发的图片
             * @param replaceLegacy 是否替换历史产物
             * @return 成功生成的版本信息
             * @throws IOException 模拟单图生成失败
             */
            @Override
            public ImageRenderView advance(UUID recordId, String skuId, String planVersion, String imageId,
                                           boolean replaceLegacy) throws IOException {
                started.countDown();
                awaitStage(started);
                if ("image-7".equals(imageId)) {
                    throw new IOException("模拟单张失败");
                }
                if ("image-8".equals(imageId)) {
                    awaitStage(releaseSlowImage);
                }
                return state(imageId, RenderStatus.COMPLETE);
            }

            /**
             * 让所有已成图版本都停留在质检中，以核对在途图片数。
             *
             * @param recordId 导入记录
             * @param skuId 选定规格
             * @param planVersion 本轮计划版本
             * @param imageId 已发布的图片
             * @param revision 具体成图版本
             * @param retry 是否要求重新审核
             * @return 通过的模拟报告
             */
            @Override
            public ImageReviewReport review(UUID recordId, String skuId, String planVersion, String imageId,
                                            String revision, boolean retry) {
                earlyReviews.countDown();
                allReviews.countDown();
                awaitStage(releaseReviews);
                return new ImageReviewReport(ImageReviewStatus.PASSED, List.of(), "fixture", null, 1);
            }
        };

        ImageBatchService batches = new ImageBatchService(generation);
        ConcurrentLinkedQueue<ImageBatchUpdate> updates = new ConcurrentLinkedQueue<>();
        assertThrows(ResponseStatusException.class, () -> batches.start(importId, sku, version,
                ImageBatchAction.GENERATE, List.of("image-1", "other"), updates::add, finished::countDown));
        batches.start(importId, sku, version, ImageBatchAction.GENERATE, ids, updates::add, finished::countDown);
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(earlyReviews.await(5, TimeUnit.SECONDS));
            releaseSlowImage.countDown();
            assertTrue(allReviews.await(5, TimeUnit.SECONDS));
        } finally {
            releaseSlowImage.countDown();
            releaseReviews.countDown();
        }
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertEquals(7, updates.stream().filter(update -> update.image() != null).count());
        assertEquals(7, updates.stream().filter(update -> update.report() != null).count());
        assertTrue(updates.stream().anyMatch(update -> "image-7".equals(update.imageId()) && update.error() != null));
    }

    /**
     * 限时等待其他单图操作进入预期阶段，避免并发回归时测试一直等待。
     *
     * @param gate 需要等待的阶段信号
     */
    private void awaitStage(CountDownLatch gate) {
        try {
            assertTrue(gate.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    /**
     * 创建可供并发测试使用的初始状态或已发布成图。
     *
     * @param id 计划图片编号
     * @param status 测试需要的生成状态
     * @return 工作台可读取的单图快照
     */
    private ImageRenderView state(String id, RenderStatus status) {
        String revision = status == RenderStatus.COMPLETE ? "model-final" : null;
        return new ImageRenderView(id, status, 0, null, false, revision, revision, null, false, null);
    }
}
