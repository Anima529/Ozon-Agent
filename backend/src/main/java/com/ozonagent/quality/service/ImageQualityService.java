package com.ozonagent.quality.service;

import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.quality.dto.ReviewIssueEditRequest;
import com.ozonagent.quality.dto.ReviewIssueChangeRequest;
import com.ozonagent.quality.model.ImageReviewIssue;
import com.ozonagent.quality.model.ImageReviewReport;
import com.ozonagent.quality.model.ImageReviewStatus;
import com.ozonagent.reasoning.NervGateReasoningClient;
import com.ozonagent.storage.ImageRenderStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 比较规格原图与已发布成图，按输出版本保存审核结论。 */
@Service
public class ImageQualityService {
    private static final Logger LOGGER = LoggerFactory.getLogger(ImageQualityService.class);
    private static final MimeType PNG = MimeType.valueOf("image/png");
    private static final Set<ImageReviewStatus> CONCLUSIONS = Set.of(
            ImageReviewStatus.PASSED, ImageReviewStatus.NEEDS_CHANGES, ImageReviewStatus.MANUAL_REVIEW);
    private static final Pattern FENCE = Pattern.compile("(?is)\\A```(?:json)?\\s*(.*?)\\s*```\\z");

    private final NervGateReasoningClient reasoning;
    private final ImageRenderStore renders;
    private final ImageReviewEdits edits;
    private final ObjectMapper mapper;
    private final ObjectReader reviewReader;
    private final String instructions;

    /**
     * 加载成图审核规则，复用现有视觉模型连接与原子文件发布能力。
     *
     * @param reasoning 共用推理模型客户端
     * @param renders 负责原子写入的本地成图存储
     * @param mapper 模型输入与本地报告的 JSON 解析器
     * @throws IOException 审核提示词无法读取
     */
    public ImageQualityService(NervGateReasoningClient reasoning, ImageRenderStore renders, ObjectMapper mapper) throws IOException {
        this.reasoning = reasoning;
        this.renders = renders;
        this.edits = new ImageReviewEdits(mapper, renders);
        this.mapper = mapper;
        this.reviewReader = mapper.readerFor(ReviewDraft.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.instructions = new ClassPathResource("prompts/image-review.txt").getContentAsString(StandardCharsets.UTF_8);
    }

    /**
     * 获取特定成图的已保存结果。报告损坏仍允许下载成图和手动重新审核。
     *
     * @param output 本版本已经发布的 PNG
     * @return 质检结果，尚未检查时为空
     */
    public ImageReviewReport read(Path output) {
        ImageReviewReport original = readOriginal(output);
        return original == null ? null : edits.read(output, original);
    }

    /**
     * 读取独立保存的模型原文，作为本次修改和恢复的依据。
     *
     * @param output 已发布的图片
     * @return 模型报告，尚未审核时为空
     */
    private ImageReviewReport readOriginal(Path output) {
        Path report = reportPath(output);
        if (!Files.isRegularFile(report)) {
            return null;
        }
        try {
            return mapper.readValue(report.toFile(), ImageReviewReport.class);
        } catch (JacksonException error) {
            LOGGER.warn("成图审核记录无法读取，文件={}，原因={}", report.getFileName(), error.getClass().getSimpleName());
            return failed("审核记录无法读取，可以重新质检。");
        }
    }

    /**
     * 兼容按模型序号修改说明和建议的旧工作台，序号不再对应原问题时提示刷新。
     *
     * @param output 本版本已发布的成图
     * @param index 原报告中从零开始的问题序号
     * @param edit 编辑前后文本及模型审核时间
     * @return 包含当前有效意见及可供恢复的模型原文的报告
     * @throws IOException 人工修改文件无法写入
     */
    public ImageReviewReport editIssue(Path output, int index, ReviewIssueEditRequest edit) throws IOException {
        ImageReviewReport report = read(output);
        String id = "model-" + index;
        if (edit == null || report == null || index < 0 || index >= report.issues().size()
                || (report.issueIds() != null && !id.equals(report.issueIds().get(index)))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "质检问题已变化，请重新查看。");
        }
        ImageReviewIssue current = report.issues().get(index);
        ImageReviewIssue previous = new ImageReviewIssue(current.category(), current.location(),
                edit.previousDetail(), edit.previousCorrection());
        ImageReviewIssue updated = new ImageReviewIssue(current.category(), current.location(), edit.detail(), edit.correction());
        return changeIssue(output, id, new ReviewIssueChangeRequest(edit.checkedAt(), previous, updated));
    }

    /**
     * 在模型审核使用的同一把锁内修改单条意见，检查版本和内容后再发布。
     *
     * @param output 当前已发布成图
     * @param id 问题的稳定编号
     * @param change 编辑前后的完整意见及原模型审核时间
     * @return 最新有效报告
     * @throws IOException 人工记录无法保存
     */
    public ImageReviewReport changeIssue(Path output, String id, ReviewIssueChangeRequest change) throws IOException {
        if (change == null || (change.previous() == null && change.issue() == null)
                || (change.issue() != null && !change.issue().hasValidFields())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择质检类别，填写画面位置、意见和修正建议，每项最多 500 字。");
        }
        Path lockPath = output.resolveSibling(output.getFileName() + ".review.lock");
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            if (lock != null) {
                ImageReviewReport original = readOriginal(output);
                if (original == null || !CONCLUSIONS.contains(original.status()) || original.checkedAt() != change.checkedAt()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "该成图尚无可编辑结论或报告已变化，请重新查看。");
                }
                return edits.change(output, original, id, change);
            }
        } catch (OverlappingFileLockException busy) {
            // 同 JVM 和其他进程写入都使用同一份版本锁，避免覆盖并发修改。
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "该成图的质检记录正在更新，请稍后重试。");
    }

    /**
     * 对同一成图版本执行一次质检。并发请求复用结果，只有明确重试失败报告时再次调用模型。
     *
     * @param output 本次质检的已发布成图
     * @param original 当前 SKU 的本地规格原图
     * @param originalType 原图的实际媒体类型
     * @param plan 已保存的当前套图计划及事实证据
     * @param image 本次检查对应的单图计划
     * @param retry 用户是否明确重试技术失败的质检
     * @return 已保存的质检结果，已有同图审核在运行时返回审核中
     * @throws IOException 质检记录无法保存
     */
    public ImageReviewReport check(Path output, Path original, MimeType originalType, ProductImagePlan plan,
                                   ImagePlan image, boolean retry) throws IOException {
        Path lockPath = output.resolveSibling(output.getFileName() + ".review.lock");
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            if (lock != null) {
                ImageReviewReport saved = read(output);
                if (saved != null && (!retry || saved.status() != ImageReviewStatus.FAILED)) {
                    return saved;
                }
                ImageReviewReport report = inspect(output, original, originalType, plan, image);
                renders.write(reportPath(output), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(report));
                return report;
            }
        } catch (OverlappingFileLockException busy) {
            // 同一 JVM 内的重复请求和其他进程持有审核锁时都等待现有调用完成。
        }
        return new ImageReviewReport(ImageReviewStatus.CHECKING, List.of(), reasoning.configuredModel(), null, 0);
    }

    /**
     * 构造一次两图对照推理，并分别处理业务审核结论与供应商故障。
     *
     * @param output 当前成图文件
     * @param original 同 SKU 规格图文件
     * @param originalType 规格图实际媒体类型
     * @param plan 当前计划与事实证据
     * @param image 要审核的单图配置
     * @return 本轮审核报告，结构错误和调用故障记为技术失败
     */
    private ImageReviewReport inspect(Path output, Path original, MimeType originalType, ProductImagePlan plan, ImagePlan image) {
        ReviewInput input = new ReviewInput(plan.skuName(), image, plan.facts());
        List<Media> pictures;
        try {
            pictures = List.of(new Media(originalType, new FileSystemResource(original)),
                    new Media(PNG, new FileSystemResource(output)));
        } catch (RuntimeException failure) {
            if (!(failure.getCause() instanceof IOException)) {
                throw failure;
            }
            LOGGER.warn("成图质检无法读取图片，skuId={}，图片={}", plan.skuId(), image.imageId());
            return failed("无法读取本地规格原图或成图。请检查素材后重新质检。");
        }
        try {
            String response = reasoning.complete("成图质检", instructions, mapper.writeValueAsString(input), pictures);
            ReviewDraft draft = parse(response);
            return new ImageReviewReport(draft.status(), List.copyOf(draft.issues()), reasoning.configuredModel(),
                    null, System.currentTimeMillis());
        } catch (ResponseStatusException failure) {
            LOGGER.warn("成图质检调用失败，skuId={}，图片={}，HTTP={}", plan.skuId(), image.imageId(), failure.getStatusCode());
            return failed(failure.getReason());
        } catch (IllegalArgumentException rejected) {
            LOGGER.warn("成图质检响应未通过校验，skuId={}，图片={}，原因={}", plan.skuId(), image.imageId(), rejected.getMessage());
            return failed(rejected.getMessage());
        }
    }

    /**
     * 验证输出只有一个审核结果，问题位置和修正建议齐全。结构异常时保留失败记录，避免自动反复调用。
     *
     * @param response 供应商返回的文本
     * @return 校验后的模型审核结果
     */
    private ReviewDraft parse(String response) {
        if (response == null || response.isBlank()) {
            throw new IllegalArgumentException("质检模型没有返回可读内容。");
        }
        String json = FENCE.matcher(response.strip()).replaceFirst("$1").strip();
        ReviewDraft draft;
        try {
            draft = reviewReader.readValue(json);
        } catch (JacksonException invalid) {
            throw new IllegalArgumentException("质检模型返回的 JSON 无法解析。");
        }
        if (draft == null || draft.status() == null || !CONCLUSIONS.contains(draft.status()) || draft.issues() == null
                || draft.issues().size() > 6 || (draft.status() == ImageReviewStatus.PASSED) != draft.issues().isEmpty()) {
            throw new IllegalArgumentException("质检结论与问题列表不一致。");
        }
        for (ImageReviewIssue issue : draft.issues()) {
            if (issue == null || !issue.hasValidFields()) {
                throw new IllegalArgumentException("质检问题缺少有效类别、位置、依据或修正建议。");
            }
        }
        return draft;
    }

    /**
     * 生成保留成图的技术失败结果，允许用户稍后只重新质检。
     *
     * @param reason 脱敏的供应商错误或结构校验提示
     * @return 技术失败结果
     */
    private ImageReviewReport failed(String reason) {
        return new ImageReviewReport(ImageReviewStatus.FAILED, List.of(), reasoning.configuredModel(),
                reason == null ? "质检暂未完成。" : reason, System.currentTimeMillis());
    }

    /**
     * 按不可变成图路径分别保存本地排版与模型新版的审核结果。
     *
     * @param output 已完成的图片路径
     * @return 对应的审核结果路径
     */
    private Path reportPath(Path output) {
        return output.resolveSibling(output.getFileName() + ".review.json");
    }

    /** 交给审核模型的商品范围、单图要求和事实证据。 */
    private record ReviewInput(
            String skuName, // 当前 SKU 名称
            ImagePlan image, // 此图原计划和准确俄语文案
            List<ProductFact> facts // 计划使用过的可追溯事实
    ) {
    }

    /** 供应商输出的单图审核结论，技术故障由程序另行记录。 */
    private record ReviewDraft(
            ImageReviewStatus status, // 通过、待修正或需人工复核
            List<ImageReviewIssue> issues // 具体问题，没有问题时为空列表
    ) {
    }
}
