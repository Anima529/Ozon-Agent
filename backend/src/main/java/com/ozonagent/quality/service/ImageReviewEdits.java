package com.ozonagent.quality.service;

import com.ozonagent.quality.dto.ReviewIssueChangeRequest;
import com.ozonagent.quality.model.ImageReviewIssue;
import com.ozonagent.quality.model.ImageReviewReport;
import com.ozonagent.quality.model.ImageReviewStatus;
import com.ozonagent.storage.ImageRenderStore;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** 在模型原报告上应用按问题编号保存的人工修改，供工作台、返工和导出读取同一结论。 */
final class ImageReviewEdits {
    private static final Pattern MANUAL_ID = Pattern.compile("manual-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private final ObjectMapper mapper;
    private final ImageRenderStore renders;

    /**
     * 复用成图存储的原子文件写入能力。
     *
     * @param mapper 本地报告序列化器
     * @param renders 成图存储
     */
    ImageReviewEdits(ObjectMapper mapper, ImageRenderStore renders) {
        this.mapper = mapper;
        this.renders = renders;
    }

    /**
     * 读回属于本次模型审核的修改。历史文件只编辑文字，问题编号按原顺序补齐。
     *
     * @param output 已发布的成图
     * @param original 模型原报告
     * @return 当前生效的报告
     */
    ImageReviewReport read(Path output, ImageReviewReport original) {
        Path file = editsPath(output);
        if (!Files.isRegularFile(file)) {
            return original;
        }
        try {
            EditedIssues saved = mapper.readValue(Files.readAllBytes(file), EditedIssues.class);
            if (saved.checkedAt() != original.checkedAt()) {
                return original;
            }
            List<String> ids = saved.issueIds() == null ? modelIds(saved.issues()) : saved.issueIds();
            return effective(original, ids, saved.issues());
        } catch (NoSuchFileException restored) {
            return original;
        } catch (IOException | JacksonException failure) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "该成图的人工质检意见读取失败。", failure);
        }
    }

    /**
     * 在审核锁内比对旧值并更新一条意见。同一目标内容重复提交会返回已有结果。
     *
     * @param output 已发布的成图
     * @param original 原始模型报告
     * @param id 原模型问题编号或人工新增问题的唯一编号
     * @param change 编辑前后的完整意见
     * @return 保存后的有效报告
     * @throws IOException 无法发布人工修改
     */
    ImageReviewReport change(Path output, ImageReviewReport original, String id, ReviewIssueChangeRequest change)
            throws IOException {
        List<String> originalIds = modelIds(original.issues());
        if (!originalIds.contains(id) && !MANUAL_ID.matcher(id).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "质检问题编号无效。");
        }
        ImageReviewReport report = read(output, original);
        List<String> ids = report.issueIds() == null ? originalIds : report.issueIds();
        Map<String, ImageReviewIssue> byId = new LinkedHashMap<>();
        // 模型问题预留原来的位置，恢复已删除的意见时仍回到原顺序。
        for (String modelId : originalIds) {
            byId.put(modelId, null);
        }
        for (int i = 0; i < ids.size(); i++) {
            byId.put(ids.get(i), report.issues().get(i));
        }
        ImageReviewIssue current = byId.get(id);
        if (Objects.equals(current, change.issue())) {
            return report;
        }
        if (!Objects.equals(current, change.previous())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "这条意见已变化，请查看最新内容后再编辑。");
        }
        byId.put(id, change.issue());
        byId.values().removeIf(Objects::isNull);
        List<String> updatedIds = List.copyOf(byId.keySet());
        List<ImageReviewIssue> issues = List.copyOf(byId.values());
        if (updatedIds.equals(originalIds) && issues.equals(original.issues())) {
            Files.deleteIfExists(editsPath(output));
            return original;
        }
        EditedIssues saved = new EditedIssues(original.checkedAt(), issues, updatedIds);
        renders.write(editsPath(output), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(saved));
        return effective(original, updatedIds, issues);
    }

    /**
     * 根据剩余意见计算有效结论，保留模型原文供单条恢复和追溯。
     *
     * @param original 模型原报告
     * @param ids 当前问题的稳定编号
     * @param issues 已应用人工操作的问题
     * @return 含有效结论及原始结论的报告
     */
    private ImageReviewReport effective(ImageReviewReport original, List<String> ids, List<ImageReviewIssue> issues) {
        ImageReviewStatus status = original.status();
        if (issues.isEmpty()) {
            status = ImageReviewStatus.PASSED;
        } else if (status == ImageReviewStatus.PASSED) {
            status = ImageReviewStatus.NEEDS_CHANGES;
        }
        return new ImageReviewReport(status, issues, original.model(), original.message(), original.checkedAt(),
                original.issues(), ids, original.status());
    }

    /**
     * 以模型原始序号为每条问题分配稳定编号。
     *
     * @param issues 原始顺序的问题
     * @return 模型问题编号
     */
    private List<String> modelIds(List<ImageReviewIssue> issues) {
        List<String> ids = new ArrayList<>();
        for (int index = 0; index < issues.size(); index++) {
            ids.add("model-" + index);
        }
        return ids;
    }

    /**
     * 定位成图版本独立的人工记录。
     *
     * @param output 已发布的成图
     * @return 人工修改文件的路径
     */
    private Path editsPath(Path output) {
        return output.resolveSibling(output.getFileName() + ".review-edits.json");
    }

    /** 历史文件缺少 issueIds 时，列表仍与模型原始问题一一对应。 */
    private record EditedIssues(
            long checkedAt, // 模型审核完成的 Unix 毫秒
            List<ImageReviewIssue> issues, // 当前有效问题
            List<String> issueIds // 有效问题的稳定编号
    ) {
    }
}
