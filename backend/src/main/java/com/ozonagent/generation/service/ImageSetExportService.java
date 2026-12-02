package com.ozonagent.generation.service;

import com.ozonagent.generation.model.GenerationView;
import com.ozonagent.generation.model.ImageRenderView;
import com.ozonagent.generation.model.ImageSetArchive;
import com.ozonagent.generation.model.ImageSetArchiveEntry;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.quality.model.ImageReviewReport;
import com.ozonagent.quality.model.ImageReviewStatus;
import com.ozonagent.quality.service.ImageQualityService;
import com.ozonagent.storage.ImagePlanStore;
import com.ozonagent.storage.ImageRenderStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectWriter;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 将当前 SKU 已发布的图片和可追溯的计划、质检记录打包。 */
@Service
public class ImageSetExportService {
    private static final Pattern ENTRY_TYPE = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
    private static final Map<String, String> TYPE_LABELS = Map.of(
            "MAIN", "主图", "SELLING_POINT", "卖点图", "DETAIL", "细节图", "DIMENSION", "尺寸图", "FUNCTION", "功能图", "SCENE", "场景图");

    private final ImagePlanStore plans;
    private final ImageRenderStore renders;
    private final ProductGenerationService generation;
    private final ImageQualityService quality;
    private final ObjectWriter json;

    /**
     * 使用已保存的计划、成图和质检记录准备下载。
     *
     * @param plans 当前 SKU 的计划存储
     * @param renders 计算已保存的套图计划版本
     * @param generation 解析可下载的图片版本和文件
     * @param quality 读取对应成图上的已保存审核结论
     * @param mapper 导出 JSON 序列化器
     */
    public ImageSetExportService(ImagePlanStore plans, ImageRenderStore renders, ProductGenerationService generation,
                                 ImageQualityService quality, ObjectMapper mapper) {
        this.plans = plans;
        this.renders = renders;
        this.generation = generation;
        this.quality = quality;
        this.json = mapper.writerWithDefaultPrettyPrinter();
    }

    /**
     * 在发送 HTTP 内容前核对计划与全部图片，固定打包顺序及每张对应的质检记录。
     *
     * @param importId 这次商品导入的 ID
     * @param skuId 工作台选定的规格
     * @param version 工作台持有的套图计划版本
     * @param includeWarnings 是否明确下载含待处理项的套图
     * @return 可直接写入 HTTP 下载流的导出快照
     * @throws IOException 计划、图片路径或质检记录无法读取
     */
    public ImageSetArchive prepare(UUID importId, String skuId, String version, boolean includeWarnings) throws IOException {
        ProductImagePlan plan = plans.read(importId, skuId);
        GenerationView current = generation.read(importId, skuId);
        if (!skuId.equals(plan.skuId()) || !version.equals(renders.version(plan)) || !version.equals(current.planVersion())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "套图计划已变更，请重新载入后下载。");
        }
        Map<String, ImageRenderView> states = new HashMap<>();
        for (ImageRenderView image : current.images()) {
            states.put(image.imageId(), image);
        }

        List<String> missing = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<ImageSetArchiveEntry> entries = new ArrayList<>();
        List<ExportedReview> reviews = new ArrayList<>();
        for (int index = 0; index < plan.images().size(); index++) {
            ImagePlan image = plan.images().get(index);
            ImageRenderView state = states.get(image.imageId());
            int order = index + 1;
            String label = "第 " + order + " 张" + TYPE_LABELS.getOrDefault(image.type(), image.type());
            if (state == null || state.artifactRevision() == null) {
                missing.add(label);
                continue;
            }
            Path output;
            try {
                output = generation.artifact(importId, skuId, version, image.imageId(), false, state.artifactRevision());
            } catch (ResponseStatusException unavailable) {
                if (unavailable.getStatusCode() != HttpStatus.NOT_FOUND) {
                    throw unavailable;
                }
                missing.add(label);
                continue;
            }
            String name = imageEntryName(order, image.type());
            ImageReviewReport report = quality.read(output);
            boolean previous = !state.artifactRevision().equals(state.attemptId());
            if (previous) {
                warnings.add(label + "沿用上一版成图");
            }
            if (report == null || report.status() != ImageReviewStatus.PASSED) {
                warnings.add(label + "（" + reviewLabel(report) + "）");
            }
            entries.add(new ImageSetArchiveEntry(name, output));
            reviews.add(new ExportedReview(image.imageId(), image.type(), name, state.artifactRevision(), previous, report));
        }
        if (!missing.isEmpty() || entries.isEmpty()) {
            String message = missing.isEmpty() ? "当前套图没有可下载的图片。" : "整套尚缺可下载成图：" + String.join("、", missing) + "。";
            throw new ResponseStatusException(HttpStatus.CONFLICT, message);
        }
        if (!warnings.isEmpty() && !includeWarnings) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "整套含待处理项：" + String.join("、", warnings) + "。请核对后下载。");
        }
        ExportedQuality manifest = new ExportedQuality(plan.skuId(), plan.skuName(), version, warnings, reviews);
        String fileName = "ozon-" + skuId.replaceAll("[^A-Za-z0-9_-]", "_") + ".zip";
        return new ImageSetArchive(fileName, List.copyOf(entries), json.writeValueAsBytes(plan), json.writeValueAsBytes(manifest));
    }

    /**
     * 顺序写入 ZIP。PNG 已经压缩，直接流式写入，避免加载整套图片到服务端内存。
     *
     * @param archive 已预检的套图及记录
     * @param output HTTP 响应输出流
     * @throws IOException 文件读取或下载流写入失败
     */
    public void write(ImageSetArchive archive, OutputStream output) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(output, StandardCharsets.UTF_8)) {
            zip.setLevel(Deflater.NO_COMPRESSION);
            for (ImageSetArchiveEntry entry : archive.images()) {
                zip.putNextEntry(new ZipEntry(entry.name()));
                Files.copy(entry.image(), zip);
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("plan.json"));
            zip.write(archive.planJson());
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("quality.json"));
            zip.write(archive.qualityJson());
            zip.closeEntry();
        }
    }

    /**
     * 使用顺序和安全的英文图型组成图片条目名，自定义图型名称在质检清单中保留。
     *
     * @param order 图片在计划中的顺序，从 1 开始
     * @param type 计划图型，可能由模型自由命名
     * @return ZIP 中的安全且唯一的 PNG 路径
     */
    private String imageEntryName(int order, String type) {
        String token = type.toLowerCase(Locale.ROOT);
        String suffix = ENTRY_TYPE.matcher(token).matches() ? "-" + token.replace('_', '-') : "";
        return String.format(Locale.ROOT, "images/%02d%s.png", order, suffix);
    }

    /**
     * 给未通过的质检状态生成导出前的简明提示。
     *
     * @param report 该版本的质检记录，未检查时为空
     * @return 工作台可显示的审核状态
     */
    private String reviewLabel(ImageReviewReport report) {
        if (report == null) {
            return "待质检";
        }
        if (report.status() == null) {
            return "质检记录不完整";
        }
        return switch (report.status()) {
            case CHECKING -> "质检中";
            case FAILED -> "质检失败";
            case NEEDS_CHANGES -> "待修正";
            case MANUAL_REVIEW -> "需人工复核";
            case PASSED -> "通过";
        };
    }

    /** ZIP 内的单图交付记录与原始质检结果。 */
    private record ExportedReview(
            String imageId, // 单图在原计划中的编号
            String type, // 完整图型，允许自定义名称
            String file, // 对应的 ZIP 内 PNG 路径
            String artifactRevision, // 打包的确切成图版本
            boolean previousVersion, // 此图使用仍可预览的上一张成图
            ImageReviewReport review // 导出时实际读取到的质检结果
    ) {
    }

    /** ZIP 内便于独立查阅的质量清单。 */
    private record ExportedQuality(
            String skuId, // 选定规格编号
            String skuName, // 商品采集记录中的规格名称
            String planVersion, // 导出发起时的套图计划版本
            List<String> warnings, // 仍待处理的成图或质检状态
            List<ExportedReview> images // 计划顺序下的成图与质检对应关系
    ) {
    }
}
