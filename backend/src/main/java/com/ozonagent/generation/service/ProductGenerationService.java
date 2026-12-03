package com.ozonagent.generation.service;

import com.ozonagent.generation.model.GenerationView;
import com.ozonagent.generation.model.ImageLayout;
import com.ozonagent.generation.model.ImageProviderReply;
import com.ozonagent.generation.model.ImageProviderReply.LookupOutcome;
import com.ozonagent.generation.model.ImageRenderView;
import com.ozonagent.generation.model.ImageRevision;
import com.ozonagent.generation.model.RenderStatus;
import com.ozonagent.generation.model.StoredImageRender;
import com.ozonagent.planning.dto.PlanEditorState;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.PlanSourceMode;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.product.model.SkuMaterialBundle;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuMaterialBundleService;
import com.ozonagent.quality.dto.ReviewIssueEditRequest;
import com.ozonagent.quality.dto.ReviewIssueChangeRequest;
import com.ozonagent.quality.model.ImageReviewIssue;
import com.ozonagent.quality.model.ImageReviewReport;
import com.ozonagent.quality.model.ImageReviewStatus;
import com.ozonagent.quality.service.ImageQualityService;
import com.ozonagent.storage.ImagePlanStore;
import com.ozonagent.storage.ImageRenderStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import org.springframework.web.server.ResponseStatusException;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 把单图计划交给图像模型，并恢复原操作及历史排版任务。 */
@Service
public class ProductGenerationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProductGenerationService.class);
    private static final String BASE = "base-image";
    private static final String MODEL_DIRECTORY = "model-final";
    private static final String LEGACY_REVISION = "legacy";
    private static final String MODEL_IMAGE = "model-image";
    private static final String REFERENCE = "reference.png";
    private static final String OUTPUT = "output.png";
    private static final long MIN_POLL_DELAY_SECONDS = 10;
    private static final long MIN_POLL_DELAY_MILLIS = MIN_POLL_DELAY_SECONDS * 1_000L;
    private static final long MISSING_QUERY_WINDOW_MILLIS = Duration.ofMinutes(5).toMillis();
    private static final long SLOW_MISSING_QUERY_AFTER_MILLIS = Duration.ofMinutes(1).toMillis();
    private static final long SLOW_MISSING_QUERY_SECONDS = 30;
    private static final String PREVIOUS_NOT_FOUND_MESSAGE = "供应商暂未查到原操作，工作台会继续查询。";

    private final ImagePlanStore plans;
    private final ImageRenderStore renders;
    private final SkuAssetService assets;
    private final SkuMaterialBundleService bundles;
    private final ImageGenerationGateway gateway;
    private final ProductImageRenderer renderer;
    private final ImageGenerationPrompt prompts;
    private final ImageQualityService quality;

    /**
     * 连接计划、素材、成图提示词和供应商，保留历史排版恢复入口。
     *
     * @param plans 已验证的套图计划
     * @param renders 持久化单图进度和产物
     * @param assets 规格原图服务
     * @param bundles 当前规格的素材清单
     * @param gateway NervGate 单图客户端
     * @param renderer 图片编解码和历史排版
     * @param prompts 整图生成的提示词模板
     * @param quality 成图质检及审核记录服务
     */
    public ProductGenerationService(ImagePlanStore plans, ImageRenderStore renders, SkuAssetService assets,
                                    SkuMaterialBundleService bundles, ImageGenerationGateway gateway,
                                    ProductImageRenderer renderer, ImageGenerationPrompt prompts, ImageQualityService quality) {
        this.plans = plans;
        this.renders = renders;
        this.assets = assets;
        this.bundles = bundles;
        this.gateway = gateway;
        this.renderer = renderer;
        this.prompts = prompts;
        this.quality = quality;
    }

    /**
     * 恢复当前 SKU 套图的所有单图进度，不发起任何外部请求。
     *
     * @param importId 导入记录
     * @param skuId 当前 SKU
     * @return 已存储的计划版本和单图进度
     * @throws IOException 计划或进度文件无法读取
     */
    public GenerationView read(UUID importId, String skuId) throws IOException {
        PlanEditorState state = plans.editor(importId, skuId);
        ProductImagePlan plan = state.plan();
        String version = renders.version(plan);
        List<ImageRenderView> views = new ArrayList<>();
        for (ImagePlan image : plan.images()) {
            String imageVersion = state.imageVersions().getOrDefault(image.imageId(), version);
            Path directory = renders.directory(importId, skuId, imageVersion, image.imageId());
            views.add(readImageView(directory, image.imageId()));
        }
        return new GenerationView(version, List.copyOf(views));
    }

    /**
     * 首次执行或继续一张图。同一计划、同一图片仅在尚无操作记录时提交一次生图。
     *
     * @param importId 导入记录
     * @param skuId 当前 SKU
     * @param version 用户发起操作时显示的计划版本
     * @param imageId 已存在于当前计划的单图编号
     * @param replaceLegacy 用户是否明确选择把历史成图升级为模型成图
     * @return 本次推进后的单图进度
     * @throws IOException 本地素材、状态或产物读写失败
     */
    public ImageRenderView advance(UUID importId, String skuId, String version, String imageId, boolean replaceLegacy)
            throws IOException {
        return advance(importId, skuId, version, imageId, replaceLegacy, false, null);
    }

    /**
     * 查询已保存的单图操作。刷新页面后的自动查询可以安全调用，即使操作记录已不存在。
     *
     * @param importId 导入记录
     * @param skuId 当前 SKU
     * @param version 工作台正在操作的计划版本
     * @param imageId 单图编号
     * @return 原操作的状态，没有记录时返回待生成状态
     * @throws IOException 计划、操作记录或图片无法读写
     */
    public ImageRenderView query(UUID importId, String skuId, String version, String imageId) throws IOException {
        return advance(importId, skuId, version, imageId, false, true, null);
    }

    /**
     * 复用当前单图计划启动一个独立的生图版本，相同操作 ID 的重发只读取当前状态。
     *
     * @param importId 当前商品导入记录
     * @param skuId 当前选定规格
     * @param version 当前套图计划摘要
     * @param imageId 要重新生成的单图编号
     * @param attemptId 用户点击时看到的旧操作版本
     * @param revisionId 本次明确发起的新操作编号
     * @return 单图最新进度及仍可下载的成图
     * @throws IOException 无法读取原计划、状态或保存新版
     */
    public ImageRenderView regenerate(UUID importId, String skuId, String version, String imageId,
                                      String attemptId, UUID revisionId) throws IOException {
        return advance(importId, skuId, version, imageId, false, false, new RegenerationCommand(attemptId, revisionId, false));
    }

    /**
     * 用户确认原操作可能仍在计费后，为等待中的图片单独提交新版。原操作已经结束时返回其结果。
     *
     * @param importId 当前商品导入记录
     * @param skuId 当前选定规格
     * @param version 工作台显示的计划版本
     * @param imageId 用户选择的计划图
     * @param attemptId 用户确认替换的原操作
     * @param revisionId 本次点击的唯一编号，重放时复用
     * @return 当前单图状态及仍可下载的成图
     * @throws IOException 素材或版本记录读写失败
     */
    public ImageRenderView resubmit(UUID importId, String skuId, String version, String imageId,
                                    String attemptId, UUID revisionId) throws IOException {
        return advance(importId, skuId, version, imageId, false, false, new RegenerationCommand(attemptId, revisionId, true));
    }

    /**
     * 查询和发布锁定各自的操作版本。另用单图锁串行创建新版，旧版慢查询不会阻塞新版的提交。
     *
     * @param importId 导入记录
     * @param skuId 当前 SKU
     * @param version 工作台正在操作的计划版本
     * @param imageId 单图编号
     * @param replaceLegacy 用户是否要求生成历史图的新版
     * @param queryOnly 自动查询是否只允许推进已存在的操作
     * @param regeneration 用户明确要求的新版本，可以为空
     * @return 单图当前进度，锁已占用时读取最近一次保存的状态
     * @throws IOException 计划、状态或图片无法读写
     */
    private ImageRenderView advance(UUID importId, String skuId, String version, String imageId,
                                    boolean replaceLegacy, boolean queryOnly, RegenerationCommand regeneration) throws IOException {
        PlanEditorState edition = requireVersion(importId, skuId, version);
        ProductImagePlan plan = edition.plan();
        ImagePlan image = requireImage(plan, imageId);
        String imageVersion = edition.imageVersions().getOrDefault(imageId, version);
        Path directory = renders.directory(importId, skuId, imageVersion, imageId);
        Files.createDirectories(directory);
        ImageRevision selected = renders.activeRevision(directory);
        Path operationDirectory = selected == null ? directory : renders.revisionDirectory(directory, selected.id());
        Path lockFile = regeneration == null ? operationDirectory.resolve("operation.lock") : directory.resolve("revision.lock");
        try (FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock lock = channel.tryLock()) {
            if (lock != null) {
                if (regeneration != null) {
                    return startRevision(importId, skuId, plan, image, directory, regeneration);
                }
                return execute(importId, skuId, plan, image, directory, selected, replaceLegacy, queryOnly);
            }
        } catch (OverlappingFileLockException busy) {
            // 同一进程内已有操作时，与其他进程持锁的情况共用下面的处理。
        }
        if (regeneration != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前图片正在处理，请稍后再操作。");
        }
        return readImageView(directory, imageId);
    }

    /**
     * 获取与当前版本绑定的成图或原参考素材。
     *
     * @param importId 导入记录
     * @param skuId 当前 SKU
     * @param version 页面显示的计划版本
     * @param imageId 对应的单图编号
     * @param reference 为 true 时读取参考图，为 false 时读取成图
     * @return 可直接通过 HTTP 预览的本地 PNG 路径
     * @throws IOException 计划或状态无法读取
     */
    public Path artifact(UUID importId, String skuId, String version, String imageId, boolean reference) throws IOException {
        return artifact(importId, skuId, version, imageId, reference, null);
    }

    /**
     * 按指定版本读取产物，省略版本时沿用工作台当前可预览的成图。
     *
     * @param importId 导入记录
     * @param skuId 当前 SKU
     * @param version 页面显示的计划版本
     * @param imageId 对应的单图编号
     * @param reference 是否读取参考图
     * @param artifactRevision 要下载的单图版本，可为空
     * @return 可直接通过 HTTP 预览的本地 PNG 路径
     * @throws IOException 计划或状态无法读取
     */
    public Path artifact(UUID importId, String skuId, String version, String imageId, boolean reference,
                         String artifactRevision) throws IOException {
        PlanEditorState edition = requireVersion(importId, skuId, version);
        ProductImagePlan plan = edition.plan();
        requireImage(plan, imageId);
        String imageVersion = edition.imageVersions().getOrDefault(imageId, version);
        Path directory = renders.directory(importId, skuId, imageVersion, imageId);
        if (artifactRevision == null) {
            ImageRenderView current = readImageView(directory, imageId);
            artifactRevision = current.artifactRevision();
            if (reference && artifactRevision == null) {
                artifactRevision = current.attemptId();
            }
        }
        directory = artifactDirectory(directory, artifactRevision);
        StoredImageRender state = renders.read(directory);
        Path path = reference ? directory.resolve(REFERENCE) : renders.output(directory, state == null ? null : state.layout());
        if (!Files.isRegularFile(path) || !reference && (state == null || state.status() != RenderStatus.COMPLETE)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "这张图的文件尚未就绪。");
        }
        return path;
    }

    /**
     * 对已发布的单图版本发起审核，使用同一个 SKU 的规格原图与该计划的证据。
     *
     * @param importId 商品导入记录
     * @param skuId 当前选定规格
     * @param version 当前套图的计划版本
     * @param imageId 要审核的图片编号
     * @param artifactRevision 工作台选定的已发布版本
     * @param retry 是否明确重试技术失败的审核
     * @return 对应成图的审核状态或已保存结果
     * @throws IOException 已保存素材、计划或审核记录无法读写
     */
    public ImageReviewReport review(UUID importId, String skuId, String version, String imageId, String artifactRevision,
                                    boolean retry) throws IOException {
        PlanEditorState edition = requireVersion(importId, skuId, version);
        ProductImagePlan plan = edition.plan();
        ImagePlan image = requireImage(plan, imageId);
        Path output = artifact(importId, skuId, version, imageId, false, artifactRevision);
        SkuMaterialBundle bundle = bundles.read(importId, skuId);
        Path original = assets.assetDirectory(importId, skuId).resolve("image");
        if (!skuId.equals(bundle.skuId()) || !plan.offerId().equals(bundle.offerId())
                || bundle.original().asset() == null || !Files.isRegularFile(original)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前 SKU 缺少可用于质检的规格原图。");
        }
        MimeType originalType = MimeType.valueOf(bundle.original().asset().contentType());
        return quality.check(output, original, originalType, plan, image, retry);
    }

    /**
     * 定位工作台显示的成图版本，只更新该图的一条质检意见。
     *
     * @param importId 商品导入记录
     * @param skuId 选定规格
     * @param version 用户看到的套图计划版本
     * @param imageId 计划图片编号
     * @param revision 已发布的成图版本
     * @param index 原报告中的问题序号
     * @param edit 用户看到的原值和希望保存的文字
     * @return 保存后的有效质检报告
     * @throws IOException 成图状态或质检记录读写失败
     */
    public ImageReviewReport editReviewIssue(UUID importId, String skuId, String version, String imageId,
                                            String revision, int index, ReviewIssueEditRequest edit) throws IOException {
        Path output = artifact(importId, skuId, version, imageId, false, revision);
        return quality.editIssue(output, index, edit);
    }

    /**
     * 定位指定版本的已发布成图，将一条人工意见的变更交给质检模块。
     *
     * @param importId 商品导入标识
     * @param skuId 选定规格
     * @param version 套图计划版本
     * @param imageId 计划图编号
     * @param revision 已发布成图版本
     * @param issueId 质检问题的稳定编号
     * @param change 编辑前后的完整意见
     * @return 当前生效的质检报告
     * @throws IOException 成图或意见读写失败
     */
    public ImageReviewReport changeReviewIssue(UUID importId, String skuId, String version, String imageId,
                                               String revision, String issueId, ReviewIssueChangeRequest change) throws IOException {
        Path output = artifact(importId, skuId, version, imageId, false, revision);
        return quality.changeIssue(output, issueId, change);
    }

    /**
     * 对单张图重新排版。原图支持提交几何位置，生成图仅复用已完成操作的底图。
     *
     * @param importId 导入记录
     * @param skuId 当前 SKU
     * @param version 已显示的计划版本
     * @param imageId 待排版的单图编号
     * @param layout 排版请求及可选的原图坐标和测量轴引用
     * @return 新成图发布后的单图进度
     * @throws IOException 底图不可读或写入成图失败
     */
    public ImageRenderView applyLayout(UUID importId, String skuId, String version, String imageId, ImageLayout layout)
            throws IOException {
        PlanEditorState edition = requireVersion(importId, skuId, version);
        ProductImagePlan plan = edition.plan();
        ImagePlan image = requireImage(plan, imageId);
        boolean redesign = layout != null && Boolean.TRUE.equals(layout.redesign());
        boolean hasGeometry = layout != null && (layout.crop() != null || layout.focus() != null
                || layout.measurements() != null && !layout.measurements().isEmpty());
        if (!redesign && !hasGeometry) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提交重新排版请求或提供原图布局。");
        }
        if (image.sourceMode() != PlanSourceMode.ORIGINAL_LAYOUT && (!redesign || hasGeometry)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "裁切、功能标注和测量线用于原图排版的计划图。");
        }
        String imageVersion = edition.imageVersions().getOrDefault(imageId, version);
        Path directory = renders.directory(importId, skuId, imageVersion, imageId);
        Files.createDirectories(directory);
        try (FileChannel channel = FileChannel.open(directory.resolve("operation.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock lock = channel.tryLock()) {
            if (lock == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "当前图片正在处理，请稍后继续。");
            }
            if (renders.read(directory) == null || renders.read(directory.resolve(MODEL_DIRECTORY)) != null
                    || renders.activeRevision(directory) != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "本地排版仅适用于已有的历史排版记录。");
            }
            publishLayout(importId, skuId, plan, image, directory, layout);
            return readImageView(directory, imageId);
        } catch (OverlappingFileLockException busy) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前图片正在处理，请稍后继续。");
        } catch (IllegalArgumentException invalidLayout) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalidLayout.getMessage());
        }
    }

    /**
     * 先校验并写入新成图，再切换状态的产物指向。生成图使用原操作保存的底图。
     *
     * @param importId 导入记录
     * @param skuId 当前 SKU
     * @param plan 已核验的原始计划
     * @param image 对应的单图计划
     * @param directory 当前单图产物目录
     * @param layout 新布局
     * @return 已保存的单图状态
     * @throws IOException 原图与成图文件无法读写
     */
    private StoredImageRender publishLayout(UUID importId, String skuId, ProductImagePlan plan, ImagePlan image,
                                            Path directory, ImageLayout layout) throws IOException {
        Path base = directory.resolve(BASE);
        boolean existingBase = Files.isRegularFile(base);
        StoredImageRender old = renders.read(directory);
        if (image.sourceMode() != PlanSourceMode.ORIGINAL_LAYOUT
                && (!existingBase || old == null || old.status() != RenderStatus.COMPLETE)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "生成图需要已有成图和底图才能重新排版。");
        }
        if (Boolean.TRUE.equals(layout.redesign()) && old != null && old.layout() != null
                && layout.crop() == null && layout.focus() == null
                && (layout.measurements() == null || layout.measurements().isEmpty())) {
            ImageLayout previous = old.layout();
            layout = new ImageLayout(previous.crop(), previous.measurements(), previous.focus(), true);
        }
        byte[] original = existingBase ? Files.readAllBytes(base)
                : reference(importId, skuId, plan.offerId(), image.materialId()).bytes();
        Path output = renders.output(directory, layout);
        byte[] rendered = renderer.render(image, renderer.decode(original), layout);
        renders.write(output, rendered);
        if (!existingBase) {
            renders.write(base, original);
        }
        Path reference = directory.resolve(REFERENCE);
        if (!Files.isRegularFile(reference) && image.sourceMode() == PlanSourceMode.ORIGINAL_LAYOUT) {
            renders.write(reference, renderer.png(renderer.decode(original)));
        }
        renders.snapshot(directory, plan);
        if (old == null) {
            old = new StoredImageRender(RenderStatus.BASE_READY, null, null, null, null, null, 0, null);
        }
        StoredImageRender result = old.publishedLayout(layout);
        renders.save(directory, result);
        return result;
    }

    /**
     * 读取当前计划，避免页面用旧编号对重新规划的图片意外触发生图。
     *
     * @param importId 导入记录
     * @param skuId 当前 SKU
     * @param version 页面显示的计划版本
     * @return 与版本匹配的计划
     * @throws IOException 计划无法读取
     */
    private PlanEditorState requireVersion(UUID importId, String skuId, String version) throws IOException {
        PlanEditorState state = plans.editor(importId, skuId);
        ProductImagePlan plan = state.plan();
        if (!skuId.equals(plan.skuId()) || !renders.version(plan).equals(version)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "套图计划已变更，请重新载入后继续。");
        }
        return state;
    }

    /**
     * 从当前计划定位可执行的单图，拒绝任意目录或其他计划的编号。
     *
     * @param plan 已加载的套图计划
     * @param imageId 请求中的编号
     * @return 已存在的单图计划
     */
    private ImagePlan requireImage(ProductImagePlan plan, String imageId) {
        return plan.images().stream().filter(image -> image.imageId().equals(imageId)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "当前计划中没有此图。"));
    }

    /**
     * 在已锁定的版本中推进生图。查询期间即便工作台切换了版本，返回的文件也只写回原操作。
     *
     * @param importId 导入记录
     * @param skuId 选定规格
     * @param plan 当前套图计划快照
     * @param image 待处理的单图计划
     * @param directory 当前图片版本目录
     * @param revision 已锁定的操作版本，首次生成或历史记录为空
     * @param replaceLegacy 用户是否选择升级这张已完成的历史图
     * @param queryOnly 本次是否只查询已保存的操作
     * @return 工作台可展示的最新状态
     * @throws IOException 本地状态、素材或文件保存失败
     */
    private ImageRenderView execute(UUID importId, String skuId, ProductImagePlan plan, ImagePlan image,
                                    Path directory, ImageRevision revision, boolean replaceLegacy, boolean queryOnly) throws IOException {
        Path modelDirectory = modelDirectory(directory, revision);
        StoredImageRender current = renders.read(modelDirectory);
        if (current != null) {
            current = recoverImage(modelDirectory, current, MODEL_IMAGE, queryOnly);
        } else {
            if (revision != null) {
                throw new IOException("已选中的生图版本缺少状态记录。");
            }
            StoredImageRender legacy = renders.read(directory);
            if (legacy != null && !replaceLegacy) {
                resumeLegacy(image, directory, legacy, queryOnly);
                return readImageView(directory, image.imageId());
            }
            if (queryOnly) {
                return readImageView(directory, image.imageId());
            }
            if (legacy != null && legacy.status() != RenderStatus.COMPLETE && legacy.status() != RenderStatus.FAILED
                    && legacy.status() != RenderStatus.NEEDS_REVIEW) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请先查询或完成历史操作。");
            }
            current = start(importId, skuId, plan, image, directory, null, List.of());
        }
        if (current.status() == RenderStatus.BASE_READY) {
            publishModelImage(modelDirectory, current);
        }
        return readImageView(directory, image.imageId());
    }

    /**
     * 在单图锁内接受用户的明确重生成操作，校验旧版本并保留上一张成功成图。
     *
     * @param importId 当前商品导入记录
     * @param skuId 当前 SKU
     * @param plan 套图计划快照
     * @param image 仅本次要替换的计划图
     * @param directory 单图操作根目录
     * @param command 客户端看到的旧操作与此点击生成的新编号
     * @return 新版进度，重复提交时返回当前状态
     * @throws IOException 状态、素材或新版产物无法读写
     */
    private ImageRenderView startRevision(UUID importId, String skuId, ProductImagePlan plan, ImagePlan image,
                                          Path directory, RegenerationCommand command) throws IOException {
        Path operation = renders.revisionDirectory(directory, command.revisionId());
        ImageRenderView current = readImageView(directory, image.imageId());
        if (renders.read(operation) != null) {
            return current;
        }
        if (!command.attemptId().equals(current.attemptId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该图片版本已变化，请重新载入后再生成。");
        }
        // 用户确认期间原操作可能已经完成，此时直接展示结果，避免多发一次付费请求。
        if (command.replacePending() && !current.status().awaitsProviderResult()) {
            return current;
        }
        if (!current.canRegenerate() || !command.replacePending() && current.status().awaitsProviderResult()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该图片当前不可重新生成，请先处理原操作。");
        }
        ImageRevision revision = new ImageRevision(command.revisionId(), current.artifactRevision());
        List<String> corrections = new ArrayList<>();
        if (current.review() != null && current.review().status() == ImageReviewStatus.NEEDS_CHANGES) {
            for (ImageReviewIssue issue : current.review().issues()) {
                corrections.add("- " + issue.location() + " · " + issue.correction());
            }
        }
        // 先锁住新版再切换当前版本，防止另一个工作台在首次提交尚未返回时并发领取同一结果。
        Files.createDirectories(operation);
        try (FileChannel channel = FileChannel.open(operation.resolve("operation.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock lock = channel.lock()) {
            StoredImageRender started = start(importId, skuId, plan, image, directory, revision, corrections);
            if (started.status() == RenderStatus.BASE_READY) {
                publishModelImage(operation, started);
            }
        }
        return readImageView(directory, image.imageId());
    }

    /**
     * 恢复旧版底图操作，并完成原有排版。已经完成的历史成图直接返回。
     *
     * @param image 对应单图计划
     * @param directory 历史记录所在目录
     * @param state 历史状态
     * @param queryOnly 本次是否只查询已存在的操作
     * @return 更新后的历史状态
     * @throws IOException 历史状态、底图或成图无法读写
     */
    private StoredImageRender resumeLegacy(ImagePlan image, Path directory,
                                          StoredImageRender state, boolean queryOnly) throws IOException {
        state = recoverImage(directory, state, BASE, queryOnly);
        if (state.status() == RenderStatus.BASE_READY) {
            state = layout(image, directory, state);
        }
        return state;
    }

    /**
     * 恢复已经落盘的图片或查询原操作。已暂停的任务仅响应明确的查询入口。
     *
     * @param directory 当前操作目录
     * @param state 已保存的单图状态
     * @param imageFile 供应商返回图片在本地使用的文件名
     * @param queryOnly 是否从查询原操作的入口调用，暂停时也只用原编号查询一次
     * @return 可继续发布的图片状态或原操作的查询状态
     * @throws IOException 无法保存查询结果
     */
    private StoredImageRender recoverImage(Path directory, StoredImageRender state, String imageFile,
                                           boolean queryOnly) throws IOException {
        boolean pausedQuery = state.status() == RenderStatus.UNCONFIRMED && queryOnly;
        if (state.status() != RenderStatus.WAITING && !pausedQuery) {
            return state;
        }
        if (Files.isRegularFile(directory.resolve(imageFile))) {
            StoredImageRender ready = state.update(RenderStatus.BASE_READY, null, null, 0, null);
            renders.save(directory, ready);
            return ready;
        }
        if (pausedQuery || System.currentTimeMillis() >= state.nextCheckAt()) {
            ImageProviderReply reply = gateway.lookup(state.idempotencyKey(), state.receiptId());
            return acceptReply(directory, state, reply, imageFile);
        }
        return state;
    }

    /**
     * 保存参考素材、渲染整图提示词，并在提交前记录实际指令和幂等键。
     *
     * @param importId 导入记录
     * @param skuId 当前规格
     * @param plan 用于记录原始依据的套图计划
     * @param image 当前单图计划
     * @param directory 当前计划的单图目录
     * @param revision 用户明确生成的新版本，首次生图时为空
     * @param corrections 此图上一张成图中有明确依据的修正建议
     * @return 可继续查询或发布模型成图的状态
     * @throws IOException 无法读取本地参考图或保存产物
     */
    private StoredImageRender start(UUID importId, String skuId, ProductImagePlan plan, ImagePlan image, Path directory,
                                    ImageRevision revision, List<String> corrections) throws IOException {
        String model = gateway.configuredModel();
        ReferenceAsset reference = reference(importId, skuId, plan.offerId(), image.materialId());
        String prompt = prompts.render(plan.skuName(), image, plan.facts(), corrections);
        Path operation = modelDirectory(directory, revision);
        renders.write(operation.resolve(REFERENCE), renderer.png(renderer.decode(reference.bytes())));
        renders.snapshot(directory, plan);
        StoredImageRender state = new StoredImageRender(RenderStatus.WAITING, "image-" + UUID.randomUUID(), model, prompt,
                null, null, System.currentTimeMillis() + MIN_POLL_DELAY_MILLIS, "已记录生图操作，正在等待成图。");
        renders.save(operation, state);
        if (revision != null) {
            renders.selectRevision(directory, revision);
        }
        ImageProviderReply reply = gateway.submit(state.idempotencyKey(), model, prompt, reference.bytes(), reference.mime());
        return acceptReply(operation, state, reply, MODEL_IMAGE);
    }

    /**
     * 从当前规格素材包读取计划已选定的原图或已核准候选图。
     *
     * @param importId 导入记录
     * @param skuId 当前选中的规格
     * @param offerId 计划绑定的商品 ID
     * @param materialId 已通过规划校验的素材编号
     * @return 带媒体类型的参考图片
     * @throws IOException 素材不能读取
     */
    private ReferenceAsset reference(UUID importId, String skuId, String offerId, String materialId) throws IOException {
        SkuMaterialBundle bundle = bundles.read(importId, skuId);
        if (!skuId.equals(bundle.skuId()) || !offerId.equals(bundle.offerId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前素材包与计划的商品或规格不同。");
        }
        boolean original = "sku".equals(materialId);
        SkuMaterial material = original ? bundle.original() : bundle.candidates().stream()
                .filter(item -> materialId.equals(item.id())).findFirst().orElse(null);
        if (material == null || material.asset() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "计划使用的参考素材尚未保存。");
        }
        Path file = original ? assets.assetDirectory(importId, skuId).resolve("image") : bundles.candidateFile(importId, material);
        if (!Files.isRegularFile(file)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "找不到计划使用的本地参考图。");
        }
        return new ReferenceAsset(Files.readAllBytes(file), material.asset().contentType());
    }

    /**
     * 保存供应商响应和原始图片，以便重启后直接从本地文件继续。
     *
     * @param directory 当前单图目录
     * @param previous 之前持久化的状态
     * @param reply 供应商本次提交或查询结果
     * @param imageFile 本次操作对应的原始图片文件名
     * @return 更新后的单图状态
     * @throws IOException 无法保存进度或底图
     */
    private StoredImageRender acceptReply(Path directory, StoredImageRender previous, ImageProviderReply reply, String imageFile)
            throws IOException {
        long now = System.currentTimeMillis();
        if (reply.lookupOutcome() == LookupOutcome.NOT_FOUND) {
            StoredImageRender missing = continueMissingLookup(directory, previous, reply, now);
            renders.save(directory, missing);
            return missing;
        }
        long retryAt = reply.status() == RenderStatus.WAITING
                ? now + Math.min(reply.retryAfterSeconds(), 604_800) * 1_000L : 0;
        StoredImageRender result = previous.update(reply.status(), reply.receiptId(), reply.supportId(), retryAt, reply.message());
        if (reply.lookupOutcome() == LookupOutcome.UNAVAILABLE && previous.status() == RenderStatus.UNCONFIRMED) {
            result = previous.update(RenderStatus.UNCONFIRMED, reply.receiptId(), reply.supportId(), 0,
                    "本次查询仍无法确认原操作，自动查询保持暂停。", previous.missingSince());
        }
        if (reply.status() == RenderStatus.BASE_READY) {
            try {
                renderer.decode(reply.image());
            } catch (IOException malformed) {
                result = result.update(RenderStatus.NEEDS_REVIEW, null, null, 0, "收到的图片无法解码，请核查原操作。");
                renders.save(directory, result);
                return result;
            }
            renders.write(directory.resolve(imageFile), reply.image());
        }
        renders.save(directory, result);
        return result;
    }

    /**
     * 为连续找不到的原操作延长查询间隔，到达等待上限后暂停自动轮询。404 本身无法确认失败或费用。
     *
     * @param directory 单图状态和提交时参考图所在目录
     * @param previous 已保存的单图操作
     * @param reply 本次查询收到的找不到结果
     * @param now 当前 Unix 毫秒
     * @return 保留原提交凭证的等待或查询暂停状态
     * @throws IOException 旧记录的参考图时间无法读取
     */
    private StoredImageRender continueMissingLookup(Path directory, StoredImageRender previous, ImageProviderReply reply, long now)
            throws IOException {
        Long savedMissingSince = previous.missingSince();
        long missingSince = savedMissingSince == null ? now : Math.min(savedMissingSince, now);
        Path submittedReference = directory.resolve(REFERENCE);
        // 旧版仅保存末次 404 的提示。已有这条提示时，用首次提交保存的参考图时间估计等待时长。
        if (savedMissingSince == null && PREVIOUS_NOT_FOUND_MESSAGE.equals(previous.message())
                && Files.isRegularFile(submittedReference)) {
            missingSince = Math.min(Files.getLastModifiedTime(submittedReference).toMillis(), now);
        }
        long missingDuration = now - missingSince;
        if (missingDuration >= MISSING_QUERY_WINDOW_MILLIS) {
            return previous.update(RenderStatus.UNCONFIRMED, reply.receiptId(), reply.supportId(), 0,
                    "供应商持续查不到原操作，已暂停自动查询。任务是否受理和计费仍待核实，可以再次查询原操作。", missingSince);
        }
        long localDelay = missingDuration >= SLOW_MISSING_QUERY_AFTER_MILLIS ? SLOW_MISSING_QUERY_SECONDS : MIN_POLL_DELAY_SECONDS;
        long delay = Math.max(localDelay, Math.min(reply.retryAfterSeconds(), 604_800));
        return previous.update(RenderStatus.WAITING, reply.receiptId(), reply.supportId(), now + delay * 1_000L,
                "供应商暂未查到原操作（HTTP 404），工作台会稍后查询。", missingSince);
    }

    /**
     * 核对模型成图可解码且比例为 3:4，按原像素发布浏览器使用的 PNG。
     *
     * @param directory 模型整图产物目录
     * @param state 已经保存供应商图片的状态
     * @return 已成功发布的记录，比例不符时返回需核查状态
     * @throws IOException 图片读取、PNG 编码或状态写入失败
     */
    private StoredImageRender publishModelImage(Path directory, StoredImageRender state) throws IOException {
        BufferedImage image = renderer.decode(Files.readAllBytes(directory.resolve(MODEL_IMAGE)));
        // 部分供应商的边长会四舍五入，允许最多一个像素的比例偏差。
        long aspectError = Math.abs(image.getWidth() * 4L - image.getHeight() * 3L);
        if (image.getWidth() >= image.getHeight() || aspectError > 4) {
            StoredImageRender review = state.update(RenderStatus.NEEDS_REVIEW, null, null, 0,
                    "模型返回成图为 " + image.getWidth() + " × " + image.getHeight() + "，与要求的 3:4 竖版不符。");
            renders.save(directory, review);
            return review;
        }
        renders.write(directory.resolve(OUTPUT), renderer.png(image));
        StoredImageRender complete = state.update(RenderStatus.COMPLETE, null, null, 0, null);
        renders.save(directory, complete);
        return complete;
    }

    /**
     * 使用已保存底图完成俄语排版。失败时保留底图，下一次仅重新排版。
     *
     * @param image 当前单图计划
     * @param directory 产物目录
     * @param state 已保存的底图状态
     * @return 已完成或带排版错误的状态
     * @throws IOException 最终文件或进度写入失败
     */
    private StoredImageRender layout(ImagePlan image, Path directory, StoredImageRender state) throws IOException {
        StoredImageRender result;
        try {
            byte[] base = Files.readAllBytes(directory.resolve(BASE));
            byte[] output = renderer.render(image, renderer.decode(base));
            renders.write(directory.resolve(OUTPUT), output);
            result = state.update(RenderStatus.COMPLETE, null, null, 0, null);
        } catch (IOException error) {
            LOGGER.warn("图片排版或保存失败，图片编号={}，类型={}，原因={}",
                    image.imageId(), image.type(), error.getClass().getSimpleName());
            result = state.update(RenderStatus.BASE_READY, null, null, 0, "底图已保存，排版暂未成功。请检查字体或文案后继续。");
        }
        renders.save(directory, result);
        return result;
    }

    /**
     * 从单图目录恢复当前可见状态，优先读取已经启动的整图操作。
     *
     * @param directory 当前单图目录
     * @param id 单图编号
     * @return 当前可见操作，尚未启动时为待生成
     * @throws IOException 状态无法读取
     */
    private ImageRenderView readImageView(Path directory, String id) throws IOException {
        ImageRevision revision = renders.activeRevision(directory);
        Path modelDirectory = modelDirectory(directory, revision);
        StoredImageRender direct = renders.read(modelDirectory);
        if (revision != null) {
            if (direct == null) {
                throw new IOException("已选中的生图版本缺少状态记录。");
            }
            String attempt = revision.id().toString();
            String previous = revision.previousArtifactRevision();
            boolean complete = hasPublishedImage(modelDirectory, direct);
            return view(directory, id, direct, false, attempt, complete ? attempt : previous, complete ? previous : null);
        }
        StoredImageRender legacy = renders.read(directory);
        String legacyArtifact = hasPublishedImage(directory, legacy) ? LEGACY_REVISION : null;
        if (direct != null) {
            boolean complete = hasPublishedImage(modelDirectory, direct);
            return view(directory, id, direct, false, MODEL_DIRECTORY, complete ? MODEL_DIRECTORY : legacyArtifact,
                    complete ? legacyArtifact : null);
        }
        return view(directory, id, legacy, true, LEGACY_REVISION, legacyArtifact, null);
    }

    /**
     * 定位某次模型操作的目录，首次生成沿用旧有存储路径。
     *
     * @param directory 当前计划的单图目录
     * @param revision 已选中的重生成版本，首次生图时为空
     * @return 一次操作的状态和文件目录
     */
    private Path modelDirectory(Path directory, ImageRevision revision) {
        if (revision == null) {
            return directory.resolve(MODEL_DIRECTORY);
        }
        return renders.revisionDirectory(directory, revision.id());
    }

    /**
     * 将工作台的产物版本转换成当前单图下的具体目录。
     *
     * @param directory 当前计划的单图目录
     * @param artifactRevision 已保存的成图版本，可为空
     * @return 单次生图或历史排版目录
     */
    private Path artifactDirectory(Path directory, String artifactRevision) {
        if (artifactRevision == null || LEGACY_REVISION.equals(artifactRevision)) {
            return directory;
        }
        if (MODEL_DIRECTORY.equals(artifactRevision)) {
            return directory.resolve(MODEL_DIRECTORY);
        }
        try {
            return renders.revisionDirectory(directory, UUID.fromString(artifactRevision));
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前图片没有这个成图版本。");
        }
    }

    /**
     * 判断某次操作是否已有可供恢复和下载的有效成图文件。
     *
     * @param directory 某次生图或历史排版目录
     * @param state 已保存的操作状态，可以为空
     * @return 状态已完成并存在输出文件时为 true
     */
    private boolean hasPublishedImage(Path directory, StoredImageRender state) {
        return state != null && state.status() == RenderStatus.COMPLETE && Files.isRegularFile(renders.output(directory, state.layout()));
    }

    /**
     * 转换为不带供应商凭证的工作台进度。
     *
     * @param directory 当前计划的单图目录
     * @param id 当前单图编号
     * @param state 已保存的本地状态，可以为空
     * @param legacyLayout 当前状态是否来自历史排版目录
     * @param attemptId 当前正在使用的生成版本
     * @param artifactRevision 当前能够预览的成图版本
     * @param previousArtifactRevision 新版完成后可供下载的上一张成功成图版本
     * @return 可公开给工作台的单图进度
     * @throws IOException 成图版本记录无法读取
     */
    private ImageRenderView view(Path directory, String id, StoredImageRender state, boolean legacyLayout, String attemptId,
                                 String artifactRevision, String previousArtifactRevision) throws IOException {
        if (state == null) {
            return new ImageRenderView(id, RenderStatus.NOT_STARTED, 0, null, false, null, null, null, false, null);
        }
        boolean canRegenerate = state.status().awaitsProviderResult()
                || state.status() == RenderStatus.COMPLETE || state.status() == RenderStatus.FAILED
                || state.status() == RenderStatus.NEEDS_REVIEW;
        ImageReviewReport review = null;
        if (quality != null && artifactRevision != null) {
            Path artifactDirectory = artifactDirectory(directory, artifactRevision);
            StoredImageRender artifactState = renders.read(artifactDirectory);
            if (hasPublishedImage(artifactDirectory, artifactState)) {
                review = quality.read(renders.output(artifactDirectory, artifactState.layout()));
            }
        }
        return new ImageRenderView(id, state.status(), state.nextCheckAt(), state.message(), legacyLayout,
                attemptId, artifactRevision, previousArtifactRevision, canRegenerate, review);
    }

    /** 单图重生成入口接收的旧版本校验值与新操作编号。 */
    private record RegenerationCommand(
            String attemptId, // 工作台看到的旧操作版本
            UUID revisionId, // 本次点击分配的操作编号
            boolean replacePending // 用户选择替换仍可能在供应商执行的原操作
    ) {
    }

    /** 经过素材包核对的本地参考文件。 */
    private record ReferenceAsset(
            byte[] bytes, // 已保存图片的原始数据
            String mime // 由素材服务解码得到的媒体类型
    ) {
    }
}
