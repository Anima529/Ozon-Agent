package com.ozonagent.quality;

import com.ozonagent.generation.service.ImageGenerationPrompt;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.PlanCopy;
import com.ozonagent.planning.model.PlanSourceMode;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.quality.model.ImageReviewReport;
import com.ozonagent.quality.model.ImageReviewStatus;
import com.ozonagent.quality.service.ImageQualityService;
import com.ozonagent.reasoning.NervGateReasoningClient;
import com.ozonagent.storage.ImageRenderStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeType;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageQualityServiceTest {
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
            super("", "", "");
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
