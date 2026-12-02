package com.ozonagent.generation;

import com.ozonagent.generation.model.ImageRevision;
import com.ozonagent.generation.model.ImageSetArchive;
import com.ozonagent.generation.model.RenderStatus;
import com.ozonagent.generation.model.StoredImageRender;
import com.ozonagent.generation.service.ImageSetExportService;
import com.ozonagent.generation.service.ProductGenerationService;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.PlanSourceMode;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.quality.model.ImageReviewIssue;
import com.ozonagent.quality.model.ImageReviewReport;
import com.ozonagent.quality.model.ImageReviewStatus;
import com.ozonagent.quality.service.ImageQualityService;
import com.ozonagent.reasoning.NervGateReasoningClient;
import com.ozonagent.storage.ImagePlanStore;
import com.ozonagent.storage.ImageRenderStore;
import com.ozonagent.storage.ImportStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageSetExportServiceTest {
    /**
     * 缺图时明确指出图型。整套可用后按顺序打包成功版本、质量结论和原计划。
     *
     * @param root 测试用的独立运行目录
     * @throws IOException 计划、测试数据或压缩包无法读写
     */
    @Test
    void requiresAllImagesAndIncludesPinnedVersionsAndReviews(@TempDir Path root) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        ImportStore imports = new ImportStore(root.toString());
        UUID importId = imports.save(new byte[]{'{', '}'});
        String sku = "sku-a";
        SkuAssetService assets = new SkuAssetService(imports, new ProductImportService(mapper), null, mapper);
        ImagePlanStore plans = new ImagePlanStore(imports, assets, mapper);
        ImageRenderStore renders = new ImageRenderStore(imports, assets, mapper);
        ImageQualityService quality = new ImageQualityService(
                new NervGateReasoningClient("", "", "", 5), renders, mapper
        );
        ProductGenerationService generation = new ProductGenerationService(plans, renders, assets, null, null, null, null, quality);
        ImageSetExportService exports = new ImageSetExportService(plans, renders, generation, quality, mapper);
        ImagePlan main = new ImagePlan("image-1", "MAIN", "展示商品全貌", "居中", PlanSourceMode.REFERENCE_GENERATION, "sku", List.of());
        ImagePlan detail = new ImagePlan("image-2", "纹理特写", "展示织纹", "近摄", PlanSourceMode.REFERENCE_GENERATION, "sku", List.of());
        ProductImagePlan plan = new ProductImagePlan("offer", sku, "丛林鹿坐垫", "fixture-model", List.of(main, detail), List.of(), List.of());
        plans.save(importId, plan);
        String version = renders.version(plan);
        Path mainDirectory = renders.directory(importId, sku, version, main.imageId());
        Path detailDirectory = renders.directory(importId, sku, version, detail.imageId());
        Path mainOutput = mainDirectory.resolve("model-final");
        Path detailOutput = detailDirectory.resolve("model-final");
        byte[] mainImage = {1, 2, 3};
        byte[] detailImage = {4, 5, 6};
        StoredImageRender complete = new StoredImageRender(RenderStatus.COMPLETE, "private-operation-key", "fixture-image", "private-prompt",
                "private-receipt", null, 0, null);
        renders.save(mainOutput, complete);
        renders.write(mainOutput.resolve("output.png"), mainImage);
        ResponseStatusException missing = assertThrows(ResponseStatusException.class,
                () -> exports.prepare(importId, sku, version, true));
        assertEquals(HttpStatus.CONFLICT, missing.getStatusCode());
        assertTrue(missing.getReason().contains("第 2 张纹理特写"));

        renders.save(detailOutput, complete);
        renders.write(detailOutput.resolve("output.png"), detailImage);
        ImageReviewReport passed = new ImageReviewReport(ImageReviewStatus.PASSED, List.of(), "review-model", null, 1);
        ImageReviewIssue issue = new ImageReviewIssue("COPY", "标题右侧", "文字被裁切", "保留右侧空白");
        ImageReviewReport needsChanges = new ImageReviewReport(ImageReviewStatus.NEEDS_CHANGES, List.of(issue), "review-model", null, 2);
        renders.write(mainOutput.resolve("output.png.review.json"), mapper.writeValueAsBytes(passed));
        renders.write(detailOutput.resolve("output.png.review.json"), mapper.writeValueAsBytes(needsChanges));

        UUID newer = UUID.randomUUID();
        renders.save(renders.revisionDirectory(mainDirectory, newer), complete.update(RenderStatus.WAITING, null, null, 10, null));
        renders.selectRevision(mainDirectory, new ImageRevision(newer, "model-final"));
        ResponseStatusException warning = assertThrows(ResponseStatusException.class,
                () -> exports.prepare(importId, sku, version, false));
        assertTrue(warning.getReason().contains("第 2 张纹理特写（待修正）"));
        assertTrue(warning.getReason().contains("第 1 张主图沿用上一版成图"));
        ImageSetArchive archive = exports.prepare(importId, sku, version, true);
        ByteArrayOutputStream written = new ByteArrayOutputStream();
        exports.write(archive, written);
        Map<String, byte[]> contents = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(written.toByteArray()))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                contents.put(entry.getName(), zip.readAllBytes());
            }
        }
        assertEquals(List.of("images/01-main.png", "images/02.png", "plan.json", "quality.json"), new ArrayList<>(contents.keySet()));
        assertArrayEquals(mainImage, contents.get("images/01-main.png"));
        assertArrayEquals(detailImage, contents.get("images/02.png"));
        assertEquals(plan, mapper.readValue(contents.get("plan.json"), ProductImagePlan.class));
        JsonNode reviews = mapper.readTree(contents.get("quality.json")).path("images");
        assertTrue(reviews.path(0).path("previousVersion").asBoolean());
        assertEquals("model-final", reviews.path(0).path("artifactRevision").asString());
        assertEquals("NEEDS_CHANGES", reviews.path(1).path("review").path("status").asString());
        assertEquals("标题右侧", reviews.path(1).path("review").path("issues").path(0).path("location").asString());
        assertFalse(reviews.toString().contains("private-"));
    }
}
