package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.ImageObservation;
import com.ozonagent.analysis.model.VisionBatchResult;
import com.ozonagent.analysis.model.VisionFinding;
import com.ozonagent.analysis.model.VisionImage;
import com.ozonagent.storage.VisionImageCache;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** 复用单图观察，只把缓存缺失的图片分批发给模型。 */
@Service
public class ProductVisionBatches {
    private static final int MAX_SUPPORTED_BATCH_IMAGES = 12;
    private static final long MAX_BYTES = 12L * 1024 * 1024;
    private static final String CACHE_VERSION = "product-image-observation-v1";

    private final ProductVisionClient vision;
    private final VisionImageCache cache;
    private final ObjectMapper mapper;
    private final int maxImages;
    private final int maxParallelBatches;
    private final ReentrantLock analysisLock = new ReentrantLock();

    /**
     * 组合视觉模型、单图观察缓存和摘要序列化组件。
     *
     * @param vision 视觉模型客户端
     * @param cache 本地单图观察存储
     * @param mapper 序列化用于计算摘要的模型设置
     * @param maxImages 单次请求可包含的图片数上限
     * @param maxParallelBatches 同时调用模型的批次数上限
     */
    public ProductVisionBatches(
            ProductVisionClient vision,
            VisionImageCache cache,
            ObjectMapper mapper,
            @Value("${ozon.analysis.max-images-per-request:4}") int maxImages,
            @Value("${ozon.analysis.max-parallel-batches}") int maxParallelBatches
    ) {
        if (maxImages < 1 || maxImages > MAX_SUPPORTED_BATCH_IMAGES) {
            throw new IllegalArgumentException("ozon.analysis.max-images-per-request 必须在 1 到 12 之间。");
        }
        if (maxParallelBatches < 1) {
            throw new IllegalArgumentException("ozon.analysis.max-parallel-batches 必须大于零。");
        }
        this.vision = vision;
        this.cache = cache;
        this.mapper = mapper;
        this.maxImages = maxImages;
        this.maxParallelBatches = maxParallelBatches;
    }

    /**
     * 图片与跨 SKU 都可复用的缓存标识。
     *
     * @param image 当前素材条目及实际文件
     * @param key 基于字节内容与模型配置的摘要
     * @param size 原始图片字节数，用于分批
     */
    private record ImageInput(
            VisionImage image,
            String key,
            long size
    ) {
    }

    /**
     * 按图片内容查询缓存，并返回整份分析，用于同步调用。
     *
     * @param images 待核对的素材，保留采集顺序和当前素材包的编号
     * @return 绑定到当前素材包的观察、已覆盖及复用的图片 ID
     * @throws IOException 读取图片或读写缓存失败
     */
    public VisionBatchResult analyze(List<VisionImage> images) throws IOException {
        return analyze(images, ignored -> {});
    }

    /**
     * 并行识别本轮缺少缓存的批次。不同分析任务依次检查共享缓存，以复用前一轮已经保存的图片。
     *
     * @param images 待核对的素材，保留采集顺序和当前素材包的编号
     * @param onProgress 缓存检查完成或一批落盘时接收当前结果
     * @return 绑定到当前素材包的观察、已覆盖及复用的图片 ID
     * @throws IOException 读取图片或读写缓存失败
     */
    public VisionBatchResult analyze(
            List<VisionImage> images,
            Consumer<VisionBatchResult> onProgress
    ) throws IOException {
        // 等待模型期间允许虚拟线程释放载体线程，同时避免其他 SKU 重复提交相同图片。
        analysisLock.lock();
        try {
            return analyzeWithCache(images, onProgress);
        } finally {
            analysisLock.unlock();
        }
    }

    /**
     * 在同一次缓存读写周期内复用图片观察，并持续报告剩余批次的执行进度。
     *
     * @param images 待核对的素材，保留当前素材包的顺序
     * @param onProgress 缓存检查完成或一批落盘时接收当前结果
     * @return 当前素材包的完整分析结果
     * @throws IOException 读取素材或读写单图观察失败
     */
    private VisionBatchResult analyzeWithCache(
            List<VisionImage> images,
            Consumer<VisionBatchResult> onProgress
    ) throws IOException {
        String model = vision.configuredModel();
        if (model == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "视觉推理接口尚未配置。");
        }

        // 1. 按图找可复用的观察，重复内容只查询和发送一次。
        List<ImageInput> inputs = eligibleInputs(images);
        Map<String, List<ImageObservation>> observations = new HashMap<>();
        List<ImageInput> missing = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        for (ImageInput input : inputs) {
            if (!visited.add(input.key())) {
                continue;
            }
            List<ImageObservation> cached = cache.read(input.key());
            if (cached == null) {
                missing.add(input);
            } else {
                observations.put(input.key(), cached);
            }
        }

        // 2. 缓存命中立即可用，后续每批完成再发布一份按素材顺序排列的快照。
        AnalysisProgress progress = new AnalysisProgress(model, images.size() - inputs.size(), inputs, observations);
        onProgress.accept(snapshot(progress));
        List<List<ImageInput>> batches = partition(missing);
        scanMissing(batches, progress, onProgress);
        return snapshot(progress);
    }

    /** 单次分析的可变进度，仅由协调线程读写。 */
    private static final class AnalysisProgress {
        private final String model;
        private final int omitted;
        private final List<ImageInput> inputs;
        private final Map<String, List<ImageObservation>> observations;
        private final Set<String> freshlyReadIds = new HashSet<>();
        private int completedBatches;

        /**
         * 初始化缓存检查后可用的素材结果。
         *
         * @param model 本轮使用的模型
         * @param omitted 因限制未纳入分析的素材数
         * @param inputs 本次分析按素材顺序排列的图片
         * @param observations 当前缓存命中的观察，后续追加新观察
         */
        private AnalysisProgress(
                String model,
                int omitted,
                List<ImageInput> inputs,
                Map<String, List<ImageObservation>> observations
        ) {
            this.model = model;
            this.omitted = omitted;
            this.inputs = inputs;
            this.observations = observations;
        }
    }

    /**
     * 将缓存和本轮新观察绑定到当前素材编号，按素材原始顺序展示。
     *
     * @param progress 当前分析已缓存和新识别的观察
     * @return 可立即展示的报告快照
     */
    private VisionBatchResult snapshot(AnalysisProgress progress) {
        List<String> analyzedIds = new ArrayList<>();
        List<String> reusedIds = new ArrayList<>();
        List<VisionFinding> findings = new ArrayList<>();
        for (ImageInput input : progress.inputs) {
            List<ImageObservation> current = progress.observations.get(input.key());
            if (current == null) {
                continue;
            }
            String assetId = input.image().material().id();
            analyzedIds.add(assetId);
            if (!progress.freshlyReadIds.contains(assetId)) {
                reusedIds.add(assetId);
            }
            for (ImageObservation observation : current) {
                findings.add(new VisionFinding(assetId, observation));
            }
        }

        return new VisionBatchResult(
                progress.model, List.copyOf(analyzedIds), List.copyOf(findings),
                progress.inputs.size(), progress.omitted, progress.completedBatches, List.copyOf(reusedIds)
        );
    }

    /**
     * 校验单张文件体积并读取内容摘要，规格图超过上限时提示补充适用图片。
     *
     * @param images 已保存的本地图片
     * @return 符合单批体积限制的素材条目
     * @throws IOException 无法读取本地文件
     */
    private List<ImageInput> eligibleInputs(List<VisionImage> images) throws IOException {
        List<ImageInput> inputs = new ArrayList<>();
        for (VisionImage image : images) {
            long size = Files.size(image.file());
            if (size > MAX_BYTES) {
                if ("sku".equals(image.material().id())) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                            "规格图超过单次视觉请求的大小上限。");
                }
                continue;
            }
            inputs.add(new ImageInput(image, imageKey(image), size));
        }
        return inputs;
    }

    /**
     * 按数量和字节体积为缺失的图片分批，保持相对采集顺序。
     *
     * @param missing 当前缓存中没有结果的图片
     * @return 只含待提交图片的批次
     */
    private List<List<ImageInput>> partition(List<ImageInput> missing) {
        List<List<ImageInput>> batches = new ArrayList<>();
        List<ImageInput> batch = new ArrayList<>();
        long batchBytes = 0;
        for (ImageInput input : missing) {
            if (batch.size() >= maxImages || batchBytes + input.size() > MAX_BYTES) {
                batches.add(List.copyOf(batch));
                batch.clear();
                batchBytes = 0;
            }
            batch.add(input);
            batchBytes += input.size();
        }
        if (!batch.isEmpty()) {
            batches.add(List.copyOf(batch));
        }
        return batches;
    }

    /**
     * 按并发上限提交请求，先返回的批次先保存并推送。单批失败后继续处理其余图片，最后汇总错误。
     *
     * @param batches 本轮需要处理的所有批次
     * @param progress 本轮图片观察与已完成批次
     * @param onProgress 每批落盘后发布快照的回调
     * @throws IOException 批次结果无法写入缓存
     */
    private void scanMissing(
            List<List<ImageInput>> batches,
            AnalysisProgress progress,
            Consumer<VisionBatchResult> onProgress
    ) throws IOException {
        if (batches.isEmpty()) {
            return;
        }
        Map<Integer, ResponseStatusException> failures = new TreeMap<>();
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletionService<List<List<ImageObservation>>> ready = new ExecutorCompletionService<>(workers);
            Map<Future<List<List<ImageObservation>>>, Integer> running = new HashMap<>();
            int next = 0;
            try {
                while (next < batches.size() || !running.isEmpty()) {
                    // 工作线程只读素材并请求模型，缓存与 SSE 快照统一由当前线程发布。
                    while (next < batches.size() && running.size() < maxParallelBatches) {
                        List<VisionImage> images = batches.get(next).stream().map(ImageInput::image).toList();
                        Future<List<List<ImageObservation>>> request = ready.submit(() -> vision.analyze(images));
                        running.put(request, next);
                        next++;
                    }
                    Future<List<List<ImageObservation>>> completed = ready.take();
                    int index = running.remove(completed);
                    try {
                        saveBatch(batches.get(index), completed.get(), progress);
                        progress.completedBatches++;
                    } catch (ExecutionException failed) {
                        Throwable cause = failed.getCause();
                        if (cause instanceof Error fatal) {
                            throw fatal;
                        }
                        ResponseStatusException problem = cause instanceof ResponseStatusException response
                                ? response : new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型调用异常", cause);
                        failures.put(index + 1, problem);
                        continue;
                    } catch (IOException failed) {
                        failures.put(index + 1, new ResponseStatusException(
                                HttpStatus.INTERNAL_SERVER_ERROR, "图片观察缓存写入失败", failed));
                    }
                    onProgress.accept(snapshot(progress));
                }
            } catch (InterruptedException interrupted) {
                workers.shutdownNow();
                Thread.currentThread().interrupt();
                throw new IOException("视觉批次调度被中断。", interrupted);
            }
        }
        if (!failures.isEmpty()) {
            throw batchFailure(failures, batches.size());
        }
    }

    /**
     * 将错误按原始批号排序，供用户定位缺失部分。后续重试会先读取本轮已经保存的观察。
     *
     * @param failures 批号与对应的模型或存储错误
     * @param total 本轮缓存未命中的总批数
     * @return 带有具体批号、供应商原因及重试提示的错误
     */
    private ResponseStatusException batchFailure(Map<Integer, ResponseStatusException> failures, int total) {
        List<String> reasons = new ArrayList<>();
        for (Map.Entry<Integer, ResponseStatusException> entry : failures.entrySet()) {
            reasons.add("第 " + entry.getKey() + "/" + total + " 批失败：" + entry.getValue().getReason());
        }
        ResponseStatusException first = failures.values().iterator().next();
        String message = "视觉分析" + String.join("；", reasons) + "。重试时会复用已经保存的图片观察。";
        return new ResponseStatusException(first.getStatusCode(), message, first);
    }

    /**
     * 保存当前批次每张图的观察。显式空观察也会保存。
     *
     * @param batch 已成功读取的批次
     * @param observations 模型为该批次返回的观察，与批次图片按顺序对应
     * @param progress 记录每张图观察和本轮新识别标记
     * @throws IOException 无法保存观察
     */
    private void saveBatch(
            List<ImageInput> batch,
            List<List<ImageObservation>> observations,
            AnalysisProgress progress
    ) throws IOException {
        for (int index = 0; index < batch.size(); index++) {
            ImageInput input = batch.get(index);
            List<ImageObservation> current = observations.get(index);
            cache.save(input.key(), current);
            progress.observations.put(input.key(), current);
            progress.freshlyReadIds.add(input.image().material().id());
        }
    }

    /**
     * 对实际图片字节和模型设置生成摘要。素材 ID、顺序和当前 SKU 无需进入键。
     *
     * @param image 待观察的本地图片
     * @return 该图片及同一视觉配置的缓存文件名摘要
     * @throws IOException 图片内容无法读取
     */
    private String imageKey(VisionImage image) throws IOException {
        MessageDigest fileDigest = newDigest();
        try (DigestInputStream input = new DigestInputStream(Files.newInputStream(image.file()), fileDigest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        byte[] serialized = mapper.writeValueAsBytes(List.of(
                CACHE_VERSION, vision.cacheSettings(), image.material().asset().contentType(),
                HexFormat.of().formatHex(fileDigest.digest())
        ));
        return HexFormat.of().formatHex(newDigest().digest(serialized));
    }

    /**
     * 初始化素材和缓存索引所用的 SHA-256 摘要计算。
     *
     * @return JDK SHA-256 摘要计算器
     */
    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
