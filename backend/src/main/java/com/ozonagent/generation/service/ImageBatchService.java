package com.ozonagent.generation.service;

import com.ozonagent.generation.dto.ImageBatchUpdate;
import com.ozonagent.generation.model.GenerationView;
import com.ozonagent.generation.model.ImageBatchAction;
import com.ozonagent.generation.model.ImageRenderView;
import com.ozonagent.generation.model.RenderStatus;
import com.ozonagent.quality.model.ImageReviewReport;
import com.ozonagent.quality.model.ImageReviewStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 按当前计划的图片数分发虚拟线程，每张图独立推进到发布、质检或等待供应商。 */
@Service
public class ImageBatchService {
    private static final Logger LOGGER = LoggerFactory.getLogger(ImageBatchService.class);
    private final ProductGenerationService generation;

    /**
     * 复用单图的素材、幂等提交、查询和质检流程。
     *
     * @param generation 已支持按图加锁的单图服务
     */
    public ImageBatchService(ProductGenerationService generation) {
        this.generation = generation;
    }

    /**
     * 先核对计划版本和全部图片，再为每个选定的图片编号启动一个任务。
     *
     * @param importId 当前导入记录
     * @param skuId 选定规格
     * @param version 用户看到的套图版本
     * @param action 此批是首次生成、查询还是质检
     * @param imageIds 用户选择或已到查询时间的图片编号
     * @param progress 单图结果就绪时通知工作台
     * @param complete 全部任务都已返回时关闭进度流
     * @throws IOException 读取现有套图进度失败
     */
    public void start(UUID importId, String skuId, String version, ImageBatchAction action, List<String> imageIds,
                      Consumer<ImageBatchUpdate> progress, Runnable complete) throws IOException {
        GenerationView view = generation.read(importId, skuId);
        if (!view.planVersion().equals(version)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "套图计划已变更，请重新载入。");
        }
        Set<String> selected = new LinkedHashSet<>(imageIds);
        List<ImageRenderView> images = view.images().stream()
                .filter(image -> selected.contains(image.imageId()))
                .toList();
        if (images.isEmpty() || images.size() != selected.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择当前计划中的图片。");
        }

        AtomicInteger remaining = new AtomicInteger(images.size());
        for (ImageRenderView image : images) {
            Thread.startVirtualThread(() -> {
                try {
                    processImage(importId, skuId, version, action, image, progress);
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        complete.run();
                    }
                }
            });
        }
    }

    /**
     * 先发布本图状态，再检查已就绪且缺少报告的版本。单图异常只回传给自己的卡片。
     *
     * @param importId 当前导入记录
     * @param skuId 选定规格
     * @param version 本轮计划版本
     * @param action 本轮请求的操作
     * @param image 分发前读取的单图进度
     * @param progress 单图进度接收方
     */
    private void processImage(UUID importId, String skuId, String version, ImageBatchAction action,
                              ImageRenderView image, Consumer<ImageBatchUpdate> progress) {
        String imageId = image.imageId();
        String reviewRevision = null;
        try {
            if (action == ImageBatchAction.GENERATE && image.status() == RenderStatus.NOT_STARTED) {
                image = generation.advance(importId, skuId, version, imageId, false);
            } else if (action == ImageBatchAction.QUERY) {
                image = generation.query(importId, skuId, version, imageId);
            }
            if (image.status() == RenderStatus.COMPLETE && image.artifactRevision() != null
                    && (image.review() == null || image.review().status() == ImageReviewStatus.CHECKING)) {
                reviewRevision = image.artifactRevision();
            }
            progress.accept(new ImageBatchUpdate(imageId, image, reviewRevision, null, null));
            if (reviewRevision != null) {
                ImageReviewReport report = generation.review(importId, skuId, version, imageId, reviewRevision, false);
                progress.accept(new ImageBatchUpdate(imageId, null, reviewRevision, report, null));
            }
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("单图批处理失败，导入={}，SKU={}，图片={}，操作={}，异常类型={}",
                    importId, skuId, imageId, action, failure.getClass().getSimpleName());
            String reason = failure instanceof ResponseStatusException problem && problem.getReason() != null
                    ? problem.getReason() : "本图处理失败，请查看后端日志。";
            progress.accept(new ImageBatchUpdate(imageId, null, reviewRevision, null, reason));
        }
    }
}
