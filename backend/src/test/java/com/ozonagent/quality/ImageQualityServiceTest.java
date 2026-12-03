package com.ozonagent.quality;

import com.ozonagent.generation.service.ImageGenerationPrompt;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.PlanCopy;
import com.ozonagent.planning.model.PlanSourceMode;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.quality.dto.ReviewIssueEditRequest;
import com.ozonagent.quality.dto.ReviewIssueChangeRequest;
import com.ozonagent.quality.model.ImageReviewIssue;
import com.ozonagent.quality.model.ImageReviewReport;
import com.ozonagent.quality.model.ImageReviewStatus;
import com.ozonagent.quality.service.ImageQualityService;
import com.ozonagent.reasoning.NervGateReasoningClient;
import com.ozonagent.storage.ImageRenderStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeType;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageQualityServiceTest {
    /**
     * 已通过的报告可补录多项问题；重复请求、删除和重新读盘都以同一成图的稳定编号为准。
     *
     * @param directory 本次验证的成图目录
     * @throws IOException 模型原稿或人工意见读写失败
     */
    @Test
    void addsAndDeletesManualFindingsOnPassedReport(@TempDir Path directory) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        StubReasoning reasoning = new StubReasoning(List.of());
        ImageQualityService quality = new ImageQualityService(reasoning, new ImageRenderStore(null, null, mapper), mapper);
        Path output = directory.resolve("output.png");
        Path modelFile = directory.resolve("output.png.review.json");
        byte[] originalBytes = mapper.writeValueAsBytes(new ImageReviewReport(ImageReviewStatus.PASSED, List.of(), "mock", null, 17));
        Files.write(modelFile, originalBytes);
        String first = "manual-00000000-0000-4000-8000-000000000001";
        String second = "manual-00000000-0000-4000-8000-000000000002";
        ImageReviewIssue issue = new ImageReviewIssue("VISUAL", "右上角", "引线遮挡吸盘", "向左移动引线");
        ReviewIssueChangeRequest add = new ReviewIssueChangeRequest(17, null, issue);
        ImageReviewReport edited = quality.changeIssue(output, first, add);
        assertEquals(ImageReviewStatus.NEEDS_CHANGES, edited.status());
        assertEquals(ImageReviewStatus.PASSED, edited.modelStatus());
        assertEquals(edited, quality.changeIssue(output, first, add));
        quality.changeIssue(output, second, add);
        ReviewIssueChangeRequest remove = new ReviewIssueChangeRequest(17, issue, null);
        quality.changeIssue(output, first, remove);
        assertEquals(List.of(second), quality.changeIssue(output, first, remove).issueIds());
        assertEquals(ImageReviewStatus.NEEDS_CHANGES, quality.read(output).status());
        assertEquals(ImageReviewStatus.PASSED, quality.changeIssue(output, second, remove).status());
        assertArrayEquals(originalBytes, Files.readAllBytes(modelFile));
        assertEquals(0, reasoning.calls);
    }

    /**
     * 从只保存文字修改的旧记录升级，检验完整字段的并发校对及删除后的原位恢复。
     *
     * @param directory 本次验证的成图目录
     * @throws IOException 无法写入审核样例或人工修改
     */
    @Test
    void editsCategoriesRestoresDeletedOriginalAndReadsLegacyEdits(@TempDir Path directory) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        ImageQualityService quality = new ImageQualityService(new StubReasoning(List.of()), new ImageRenderStore(null, null, mapper), mapper);
        Path output = directory.resolve("item.png");
        ImageReviewIssue first = new ImageReviewIssue("FACT", "右侧", "标注不清", "调整引线");
        ImageReviewIssue second = new ImageReviewIssue("COPY", "标题", "文字裁切", "缩小字号");
        ImageReviewIssue oldEdit = new ImageReviewIssue("FACT", "右侧", "引线遮挡", "调整引线");
        ImageReviewIssue updated = new ImageReviewIssue("VISUAL", "右下吸盘", oldEdit.detail(), oldEdit.correction());
        ImageReviewReport original = new ImageReviewReport(ImageReviewStatus.NEEDS_CHANGES, List.of(first, second), "mock", null, 19);
        Files.write(directory.resolve("item.png.review.json"), mapper.writeValueAsBytes(original));
        Files.writeString(directory.resolve("item.png.review-edits.json"),
                "{\"checkedAt\":19,\"issues\":" + mapper.writeValueAsString(List.of(oldEdit, second)) + "}");
        assertEquals(List.of("model-0", "model-1"), quality.read(output).issueIds());
        quality.changeIssue(output, "model-0", new ReviewIssueChangeRequest(19, oldEdit, updated));
        assertEquals(updated, quality.read(output).issues().getFirst());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> quality.changeIssue(output,
                "model-0", new ReviewIssueChangeRequest(19, oldEdit, null))).getStatusCode().value());
        assertEquals(List.of("model-1"), quality.changeIssue(output, "model-0",
                new ReviewIssueChangeRequest(19, updated, null)).issueIds());
        quality.changeIssue(output, "model-1", new ReviewIssueChangeRequest(19, second, null));
        assertEquals(ImageReviewStatus.PASSED, quality.read(output).status());
        quality.changeIssue(output, "model-1", new ReviewIssueChangeRequest(19, null, second));
        quality.changeIssue(output, "model-0", new ReviewIssueChangeRequest(19, null, first));
        assertEquals(original, quality.read(output));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> quality.changeIssue(output,
                "model-0", new ReviewIssueChangeRequest(18, first, null))).getStatusCode().value());
    }

    /**
     * 在旧版双问题报告上分别编辑和回退，核对原文件、并发写入和其他成图版本的隔离。
     *
     * @param directory 隔离的质检报告目录
     * @throws IOException 测试文件读写失败
     */
    @Test
    void editsOneIssueAndRestoresModelTextWithoutInference(@TempDir Path directory) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        StubReasoning reasoning = new StubReasoning(List.of());
        ImageQualityService quality = new ImageQualityService(reasoning, new ImageRenderStore(null, null, mapper), mapper);
        Path first = directory.resolve("output.png");
        Path other = directory.resolve("layout-v2.png");
        Path modelFile = directory.resolve("output.png.review.json");
        Files.writeString(modelFile, """
                {"status":"NEEDS_CHANGES","model":"mock","checkedAt":42,"issues":[
                 {"category":"FACT","location":"鞋底圆框","detail":"看不清纹路","correction":"移走圆框"},
                 {"category":"COPY","location":"标题末尾","detail":"文字被截断","correction":"增加留白"}]}
                """);
        Files.copy(modelFile, directory.resolve("layout-v2.png.review.json"));
        byte[] originalBytes = Files.readAllBytes(modelFile);
        ImageReviewReport original = quality.read(first);
        ImageReviewIssue firstIssue = original.issues().getFirst();

        ReviewIssueEditRequest edit = new ReviewIssueEditRequest(42, firstIssue.detail(), firstIssue.correction(),
                "引线与纹路未对应", "将引线指向可见的鞋底边缘");
        ImageReviewReport edited = quality.editIssue(first, 0, edit);
        assertEquals(original.issues(), edited.modelIssues());
        assertEquals(edited, quality.read(first));
        assertEquals(edited, quality.editIssue(first, 0, edit));
        assertEquals(original, quality.read(other));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> quality.editIssue(first, 0,
                new ReviewIssueEditRequest(42, firstIssue.detail(), firstIssue.correction(), "另一条意见", "另一条建议")))
                .getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> quality.editIssue(first, 0,
                new ReviewIssueEditRequest(42, edit.detail(), edit.correction(), " ", "保留鞋底")))
                .getStatusCode().value());

        quality.editIssue(first, 1, new ReviewIssueEditRequest(42, "文字被截断", "增加留白", "末字被截断", "右移边界"));
        ImageReviewReport partial = quality.editIssue(first, 0, new ReviewIssueEditRequest(42, edit.detail(),
                edit.correction(), firstIssue.detail(), firstIssue.correction()));
        assertEquals(firstIssue, partial.issues().getFirst());
        assertEquals("右移边界", partial.issues().get(1).correction());
        quality.editIssue(first, 1, new ReviewIssueEditRequest(42, "末字被截断", "右移边界", "文字被截断", "增加留白"));
        assertEquals(original, quality.read(first));
        assertArrayEquals(originalBytes, Files.readAllBytes(modelFile));
        assertEquals(0, reasoning.calls);
    }

    /**
     * 同一成图复用审核结果。结构错误只在用户重试时重审，新版审核落在独立路径。
     *
     * @param directory 本次测试使用的隔离目录
     * @throws IOException 无法读取提示词或写入审核记录
     */
    @Test
    void persistsReviewPerArtifactAndRetriesTechnicalFailure(@TempDir Path directory) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        StubReasoning reasoning = new StubReasoning(List.of("""
                {"status":"NEEDS_CHANGES","issues":[{"category":"COPY","location":"标题右端",
                 "detail":"最后一个字母被裁切","correction":"保留文字并增加右侧留白"}]}
                """, "{\"status\":\"NEEDS_CHANGES\",\"issues\":[]}", "{\"status\":\"PASSED\",\"issues\":[]}"));
        ImageQualityService quality = new ImageQualityService(reasoning, new ImageRenderStore(null, null, mapper), mapper);
        ImagePlan image = new ImagePlan("image-1", "DETAIL", "展示表面", "局部特写", PlanSourceMode.REFERENCE_GENERATION,
                "sku", List.of(new PlanCopy("sku-name", "Фактура")));
        ProductImagePlan plan = new ProductImagePlan("offer", "sku", "丛林鹿坐垫", "text-model",
                List.of(image), List.of(), List.of());
        Path original = directory.resolve("sku.jpg");
        Path first = directory.resolve("initial.png");
        Path revision = directory.resolve("revision.png");
        MimeType jpeg = MimeType.valueOf("image/jpeg");
        Files.write(original, new byte[]{1});
        Files.write(first, new byte[]{2});
        Files.write(revision, new byte[]{3});

        ImageReviewReport issue = quality.check(first, original, jpeg, plan, image, false);
        assertEquals(ImageReviewStatus.NEEDS_CHANGES, issue.status());
        assertEquals("标题右端", issue.issues().getFirst().location());
        assertEquals(issue, quality.check(first, original, jpeg, plan, image, false));
        String prompt = new ImageGenerationPrompt().render(plan.skuName(), image, plan.facts(),
                List.of(issue.issues().getFirst().correction()));
        assertTrue(prompt.contains("保留文字并增加右侧留白"));
        assertTrue(prompt.contains("Фактура"));

        ImageReviewReport failure = quality.check(revision, original, jpeg, plan, image, false);
        assertEquals(ImageReviewStatus.FAILED, failure.status());
        assertEquals(failure, quality.check(revision, original, jpeg, plan, image, false));
        assertEquals(ImageReviewStatus.PASSED, quality.check(revision, original, jpeg, plan, image, true).status());
        assertEquals(issue, quality.read(first));
        assertEquals(3, reasoning.calls);
    }

    /** 逐次返回审核样例，检查调用确实附带原图和成图两张证据。 */
    private static final class StubReasoning extends NervGateReasoningClient {
        private final List<String> responses;
        private int calls;

        /**
         * 提供本次测试的模型回复序列。
         *
         * @param responses 已准备的审核结果
         */
        private StubReasoning(List<String> responses) {
            super("", "", "", 5);
            this.responses = responses;
        }

        /**
         * 返回可写入报告的测试模型名称。
         *
         * @return 本地模拟模型名称
         */
        @Override
        public String configuredModel() {
            return "review-fixture";
        }

        /**
         * 核对审核上下文与证据输入，取出下一份模型回复。
         *
         * @param purpose 审核步骤名称
         * @param instructions 资源文件中的审核规则
         * @param userText 当前 SKU 的规划证据
         * @param media 按原图、成图排列的附件
         * @return 本轮模拟回复
         */
        @Override
        public String complete(String purpose, String instructions, String userText, List<Media> media) {
            assertEquals("成图质检", purpose);
            assertTrue(instructions.contains("第 1 张附件"));
            assertTrue(userText.contains("Фактура"));
            assertEquals(2, media.size());
            return responses.get(calls++);
        }
    }
}
