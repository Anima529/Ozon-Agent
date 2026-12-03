package com.ozonagent.generation;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.generation.controller.ProductGenerationController;
import com.ozonagent.generation.model.ImageProviderReply;
import com.ozonagent.generation.model.ImageProviderReply.LookupOutcome;
import com.ozonagent.generation.model.ImageCrop;
import com.ozonagent.generation.model.ImageLayout;
import com.ozonagent.generation.model.ImageRenderView;
import com.ozonagent.generation.model.LayoutPoint;
import com.ozonagent.generation.model.MeasurementLine;
import com.ozonagent.generation.model.RenderStatus;
import com.ozonagent.generation.model.StoredImageRender;
import com.ozonagent.generation.service.ImageGenerationGateway;
import com.ozonagent.generation.service.ImageGenerationPrompt;
import com.ozonagent.generation.service.ProductGenerationService;
import com.ozonagent.generation.service.ProductImageRenderer;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.PlanCopy;
import com.ozonagent.planning.model.PlanSourceMode;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.product.model.ProductImageSource;
import com.ozonagent.product.model.SkuAsset;
import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.product.model.SkuMaterialBundle;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuImageDownloader;
import com.ozonagent.product.service.SkuMaterialBundleService;
import com.ozonagent.storage.ImagePlanStore;
import com.ozonagent.storage.ImageRenderStore;
import com.ozonagent.storage.ImportStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProductGenerationTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ProductImageRenderer renderer = new ProductImageRenderer();

    /**
     * 验证历史本地排版可恢复，新版收取模型成图，并在断线和重启后继续原操作。
     *
     * @param root 本次测试的隔离运行目录
     * @throws IOException 测试素材或成图无法读写
     */
    @Test
    void publishesTheModelImageAndResumesWithoutResubmitting(@TempDir Path root) throws IOException {
        String sku = "selected";
        ImportStore imports = new ImportStore(root.toString());
        UUID importId = imports.save("""
                {"offerId":"offer","productName":"坐垫","skuList":[{"_skuId":"selected","name":"方形坐垫"}]}
                """.getBytes(StandardCharsets.UTF_8));
        ProductImportService parser = new ProductImportService(mapper);
        SkuImageDownloader downloader = new SkuImageDownloader();
        SkuAssetService assets = new SkuAssetService(imports, parser, downloader, mapper);
        SkuMaterialBundleService bundles = new SkuMaterialBundleService(imports, parser, assets, mapper);
        ImagePlanStore plans = new ImagePlanStore(imports, assets, mapper);
        ImageRenderStore renders = new ImageRenderStore(imports, assets, mapper);
        byte[] fixture = renderer.png(new BufferedImage(24, 24, BufferedImage.TYPE_INT_RGB));
        BufferedImage modelImage = new BufferedImage(48, 64, BufferedImage.TYPE_INT_RGB);
        modelImage.setRGB(22, 33, 0x185ABC);
        byte[] modelPng = renderer.png(modelImage);
        ImagePlan main = new ImagePlan("image-1", "MAIN", "主图", "保留主体轮廓", PlanSourceMode.REFERENCE_GENERATION,
                "sku", List.of(new PlanCopy("sku-name", "Подушка на стул")));
        ImagePlan size = new ImagePlan("image-2", "DIMENSION", "尺寸", "展示本体尺寸", PlanSourceMode.ORIGINAL_LAYOUT,
                "sku", List.of(new PlanCopy("product-dimensions", "30 × 30 см")));
        ProductImagePlan plan = new ProductImagePlan("offer", sku, "方形坐垫", "text-model", List.of(main, size), List.of(), List.of());
        plans.save(importId, plan);
        String version = renders.version(plan);

        Path assetDirectory = assets.assetDirectory(importId, sku);
        Files.createDirectories(assetDirectory);
        Files.write(assetDirectory.resolve("image"), fixture);
        String skuKey = assetDirectory.getFileName().toString();
        Path manifest = imports.directory(importId).resolve("material-bundles").resolve(skuKey).resolve("manifest.json");
        Files.createDirectories(manifest.getParent());
        SkuAsset asset = new SkuAsset("offer", sku, "skuList[0]._skuImage", null, null, 24, 24, "image/png", null);
        SkuMaterial original = new SkuMaterial("sku", new ProductImageSource(asset.sourceField(), null, null), asset, null);
        mapper.writeValue(manifest.toFile(), new SkuMaterialBundle("offer", sku, original, List.of()));

        Path legacySizeDirectory = renders.directory(importId, sku, version, size.imageId());
        renders.write(legacySizeDirectory.resolve("base-image"), fixture);
        renders.save(legacySizeDirectory, new StoredImageRender(RenderStatus.BASE_READY, null, null, null, null, null, 0, null));
        Path imageDirectory = renders.directory(importId, sku, version, main.imageId()).resolve("model-final");
        FakeGateway gateway = new FakeGateway(imageDirectory, renders, modelPng);
        ImageGenerationPrompt prompts = new ImageGenerationPrompt();
        ProductGenerationService service = new ProductGenerationService(plans, renders, assets, bundles, gateway, renderer, prompts, null);
        assertEquals(RenderStatus.NOT_STARTED, service.query(importId, sku, version, main.imageId()).status());
        assertEquals(0, gateway.submissions);
        assertThrows(ResponseStatusException.class, () -> service.advance(importId, sku, version, size.imageId(), true));
        assertEquals(RenderStatus.COMPLETE, service.advance(importId, sku, version, size.imageId(), false).status());
        assertTrue(service.read(importId, sku).images().get(1).legacyLayout());
        assertEquals(0, gateway.submissions);
        assertNull(renders.read(renders.directory(importId, sku, version, size.imageId())).idempotencyKey());
        Path initialSize = service.artifact(importId, sku, version, size.imageId(), false);
        ImageCrop crop = new ImageCrop(new LayoutPoint(0.1, 0.1), new LayoutPoint(0.9, 0.9));
        MeasurementLine firstAxis = new MeasurementLine(0, 0, new LayoutPoint(0.2, 0.65), new LayoutPoint(0.8, 0.65), 0.06);
        ImageLayout newLayout = new ImageLayout(crop, List.of(firstAxis));
        assertEquals(RenderStatus.COMPLETE, service.applyLayout(importId, sku, version, size.imageId(), newLayout).status());
        Path adjustedSize = service.artifact(importId, sku, version, size.imageId(), false);
        assertNotEquals(initialSize, adjustedSize);
        assertTrue(Files.isRegularFile(initialSize));
        assertEquals(0, gateway.submissions);

        MeasurementLine unsupportedAxis = new MeasurementLine(0, 2, firstAxis.start(), firstAxis.end(), firstAxis.offset());
        ImageLayout invalidLayout = new ImageLayout(crop, List.of(unsupportedAxis));
        assertThrows(ResponseStatusException.class, () -> service.applyLayout(importId, sku, version, size.imageId(), invalidLayout));
        assertEquals(adjustedSize, service.artifact(importId, sku, version, size.imageId(), false));
        assertThrows(ResponseStatusException.class, () -> service.applyLayout(importId, sku, version, main.imageId(), newLayout));
        ImageLayout redesign = new ImageLayout(null, null, null, true);
        assertThrows(ResponseStatusException.class, () -> service.applyLayout(importId, sku, version, main.imageId(), redesign));

        assertEquals(RenderStatus.WAITING, service.advance(importId, sku, version, main.imageId(), false).status());
        assertNotNull(renders.read(imageDirectory).idempotencyKey());
        assertEquals(RenderStatus.WAITING, service.query(importId, sku, version, main.imageId()).status());
        assertEquals(1, gateway.submissions);
        assertEquals(0, gateway.queries);

        StoredImageRender waiting = renders.read(imageDirectory);
        renders.save(imageDirectory, waiting.update(RenderStatus.WAITING, null, null, 0, waiting.message()));
        ProductGenerationService restarted = new ProductGenerationService(plans, renders, assets, bundles, gateway, renderer, prompts, null);
        assertEquals(RenderStatus.COMPLETE, restarted.query(importId, sku, version, main.imageId()).status());
        assertEquals(RenderStatus.COMPLETE, restarted.advance(importId, sku, version, main.imageId(), false).status());
        assertEquals(1, gateway.submissions);
        assertEquals(1, gateway.queries);
        Path output = restarted.artifact(importId, sku, version, main.imageId(), false);
        BufferedImage rendered = renderer.decode(Files.readAllBytes(output));
        assertEquals(48, rendered.getWidth());
        assertEquals(64, rendered.getHeight());
        assertArrayEquals(modelPng, Files.readAllBytes(output));
        assertEquals(modelImage.getRGB(22, 33), rendered.getRGB(22, 33));
        assertFalse(restarted.read(importId, sku).images().getFirst().legacyLayout());
        assertThrows(ResponseStatusException.class, () -> restarted.applyLayout(importId, sku, version, main.imageId(), redesign));

        Path sizeModelDirectory = legacySizeDirectory.resolve("model-final");
        FakeGateway invalidRatio = new FakeGateway(sizeModelDirectory, renders, fixture);
        ProductGenerationService upgrade = new ProductGenerationService(plans, renders, assets, bundles,
                invalidRatio, renderer, prompts, null);
        assertEquals(RenderStatus.WAITING, upgrade.advance(importId, sku, version, size.imageId(), true).status());
        assertTrue(renders.read(sizeModelDirectory).prompt().contains("30 × 30 см"));
        assertEquals(RenderStatus.WAITING, upgrade.advance(importId, sku, version, size.imageId(), true).status());
        assertEquals(1, invalidRatio.submissions);
        StoredImageRender sizeWaiting = renders.read(sizeModelDirectory);
        renders.save(sizeModelDirectory, sizeWaiting.update(RenderStatus.WAITING, null, null, 0, sizeWaiting.message()));
        assertEquals(RenderStatus.NEEDS_REVIEW, upgrade.advance(importId, sku, version, size.imageId(), false).status());
        assertTrue(Files.isRegularFile(adjustedSize));
        assertArrayEquals(fixture, Files.readAllBytes(sizeModelDirectory.resolve("model-image")));
        assertFalse(Files.exists(sizeModelDirectory.resolve("output.png")));

        // 只为尺寸图创建独立操作，并保留主图和之前完成的尺寸图。
        UUID revisionId = UUID.randomUUID();
        Path revisionDirectory = renders.revisionDirectory(legacySizeDirectory, revisionId);
        FakeGateway revisedGateway = new FakeGateway(revisionDirectory, renders, modelPng);
        ProductGenerationService revised = new ProductGenerationService(plans, renders, assets, bundles,
                revisedGateway, renderer, prompts, null);
        String originalAttempt = revised.read(importId, sku).images().get(1).attemptId();
        ImageRenderView running = revised.regenerate(importId, sku, version, size.imageId(), originalAttempt, revisionId);
        assertEquals(RenderStatus.WAITING, running.status());
        assertEquals(revisionId.toString(), running.attemptId());
        assertNotEquals(renders.read(sizeModelDirectory).idempotencyKey(), renders.read(revisionDirectory).idempotencyKey());
        assertEquals(adjustedSize, revised.artifact(importId, sku, version, size.imageId(), false));
        assertEquals(running, revised.regenerate(importId, sku, version, size.imageId(), originalAttempt, revisionId));
        assertThrows(ResponseStatusException.class,
                () -> revised.regenerate(importId, sku, version, size.imageId(), running.attemptId(), UUID.randomUUID()));
        assertEquals(1, revisedGateway.submissions);

        StoredImageRender revisionWaiting = renders.read(revisionDirectory);
        renders.save(revisionDirectory, revisionWaiting.update(RenderStatus.WAITING, null, null, 0, revisionWaiting.message()));
        ProductGenerationService reloaded = new ProductGenerationService(plans, renders, assets, bundles,
                revisedGateway, renderer, prompts, null);
        ImageRenderView done = reloaded.query(importId, sku, version, size.imageId());
        assertEquals(RenderStatus.COMPLETE, done.status());
        assertEquals(revisionId.toString(), done.artifactRevision());
        assertEquals(adjustedSize, reloaded.artifact(importId, sku, version, size.imageId(), false, done.previousArtifactRevision()));
        assertEquals(revisionDirectory.resolve("output.png"), reloaded.artifact(importId, sku, version, size.imageId(), false));
        assertEquals(output, reloaded.artifact(importId, sku, version, main.imageId(), false));
        assertEquals(done, reloaded.regenerate(importId, sku, version, size.imageId(), originalAttempt, revisionId));
        assertThrows(ResponseStatusException.class,
                () -> reloaded.regenerate(importId, sku, version, size.imageId(), originalAttempt, UUID.randomUUID()));
        assertEquals(1, revisedGateway.submissions);

        plans.save(importId, new ProductImagePlan("offer", sku, "新计划", "text-model", List.of(main), List.of(), List.of()));
        assertEquals(RenderStatus.NOT_STARTED, restarted.read(importId, sku).images().getFirst().status());
        assertThrows(ResponseStatusException.class, () -> restarted.advance(importId, sku, version, main.imageId(), false));
        assertTrue(Files.isRegularFile(output));
    }

    /**
     * 连续查不到原操作时停止自动查询，仍可用原幂等键取回迟到的成图。
     *
     * @param root 隔离的运行目录
     * @throws IOException 测试状态或图片读写失败
     */
    @Test
    void pausesMissingOriginalLookupAndRecoversWithoutResubmitting(@TempDir Path root) throws IOException {
        String sku = "selected";
        ImportStore imports = new ImportStore(root.toString());
        UUID importId = imports.save("{}".getBytes(StandardCharsets.UTF_8));
        SkuAssetService assets = new SkuAssetService(imports, new ProductImportService(mapper), new SkuImageDownloader(), mapper);
        ImagePlanStore plans = new ImagePlanStore(imports, assets, mapper);
        ImageRenderStore renders = new ImageRenderStore(imports, assets, mapper);
        ImagePlan detail = new ImagePlan("image-1", "DETAIL", "展示细节", "局部特写",
                PlanSourceMode.REFERENCE_GENERATION, "sku", List.of());
        ProductImagePlan plan = new ProductImagePlan("offer", sku, "坐垫", "text-model", List.of(detail), List.of(), List.of());
        plans.save(importId, plan);
        String version = renders.version(plan);
        Path directory = renders.directory(importId, sku, version, detail.imageId()).resolve("model-final");
        byte[] picture = renderer.png(new BufferedImage(48, 64, BufferedImage.TYPE_INT_RGB));
        FakeGateway gateway = new FakeGateway(directory, renders, picture);
        gateway.firstKey = "original-key";
        gateway.lookupReply = new ImageProviderReply(RenderStatus.WAITING, null, null, "query-request", 10,
                "找不到原操作", LookupOutcome.NOT_FOUND);
        ProductGenerationService generation = new ProductGenerationService(plans, renders, assets, null,
                gateway, renderer, new ImageGenerationPrompt(), null);
        renders.save(directory, new StoredImageRender(RenderStatus.WAITING, gateway.firstKey, "test-image-model", "提示词",
                null, "submit-request", 0, null));

        assertEquals(RenderStatus.WAITING, generation.query(importId, sku, version, detail.imageId()).status());
        StoredImageRender waiting = renders.read(directory);
        assertNotNull(waiting.missingSince());
        assertTrue(waiting.nextCheckAt() > waiting.missingSince());
        assertEquals("submit-request", waiting.supportId());
        long earlier = waiting.missingSince() - Duration.ofMinutes(6).toMillis();
        renders.save(directory, waiting.update(RenderStatus.WAITING, null, null, 0, waiting.message(), earlier));
        assertEquals(RenderStatus.UNCONFIRMED, generation.query(importId, sku, version, detail.imageId()).status());
        assertEquals(0, renders.read(directory).nextCheckAt());
        assertEquals(RenderStatus.UNCONFIRMED, generation.read(importId, sku).images().getFirst().status());
        assertEquals(RenderStatus.UNCONFIRMED, generation.advance(importId, sku, version, detail.imageId(), false).status());
        assertThrows(ResponseStatusException.class, () -> generation.regenerate(importId, sku, version, detail.imageId(),
                generation.read(importId, sku).images().getFirst().attemptId(), UUID.randomUUID()));
        assertEquals(2, gateway.queries);

        gateway.lookupReply = new ImageProviderReply(RenderStatus.WAITING, null, null, null, 10,
                "连接重置", LookupOutcome.UNAVAILABLE);
        assertEquals(RenderStatus.UNCONFIRMED, generation.query(importId, sku, version, detail.imageId()).status());
        gateway.lookupReply = null;
        assertEquals(RenderStatus.COMPLETE, generation.query(importId, sku, version, detail.imageId()).status());
        assertEquals(4, gateway.queries);
        assertEquals(0, gateway.submissions);
        assertArrayEquals(picture, Files.readAllBytes(generation.artifact(importId, sku, version, detail.imageId(), false)));
    }

    /**
     * 通过单图 HTTP 入口替换正在查询的请求，核对慢查询、重复点击和过期页面都不能覆盖新图或重复提交。
     *
     * @param pendingStatus 原操作处于自动查询或已暂停查询
     * @param root 测试独享的商品和成图目录
     * @throws Exception 单图请求、模拟查询或文件检查失败
     */
    @ParameterizedTest
    @EnumSource(value = RenderStatus.class, names = {"WAITING", "UNCONFIRMED"})
    void resubmitsWhileLookupIsInFlight(RenderStatus pendingStatus, @TempDir Path root) throws Exception {
        String sku = "selected";
        ImportStore imports = new ImportStore(root.toString());
        UUID importId = imports.save("{}".getBytes(StandardCharsets.UTF_8));
        SkuAssetService assets = new SkuAssetService(imports, new ProductImportService(mapper), new SkuImageDownloader(), mapper);
        ImagePlanStore plans = new ImagePlanStore(imports, assets, mapper);
        ImageRenderStore renders = new ImageRenderStore(imports, assets, mapper);
        ImagePlan image = new ImagePlan("image-1", "DETAIL", "细节", "近景", PlanSourceMode.REFERENCE_GENERATION, "sku", List.of());
        ProductImagePlan plan = new ProductImagePlan("offer", sku, "坐垫", "model", List.of(image), List.of(), List.of());
        plans.save(importId, plan);
        String version = renders.version(plan);
        Path directory = renders.directory(importId, sku, version, image.imageId());
        Path original = directory.resolve("model-final");
        renders.save(original, new StoredImageRender(pendingStatus, "old-key", "model", "原提示词", null, null, 0, null));

        byte[] picture = renderer.png(new BufferedImage(48, 64, BufferedImage.TYPE_INT_RGB));
        Path asset = assets.assetDirectory(importId, sku);
        Files.createDirectories(asset);
        Files.write(asset.resolve("image"), picture);
        SkuMaterialBundleService bundles = mock(SkuMaterialBundleService.class);
        SkuAsset source = new SkuAsset("offer", sku, "_skuImage", null, null, 48, 64, "image/png", null);
        SkuMaterial material = new SkuMaterial("sku", new ProductImageSource(source.sourceField(), null, null), source, null);
        when(bundles.read(importId, sku)).thenReturn(new SkuMaterialBundle("offer", sku, material, List.of()));

        // 让原查询保持在途，直到新版已被选中，随后模拟供应商才交付旧图。
        ImageGenerationGateway gateway = mock(ImageGenerationGateway.class);
        CountDownLatch querying = new CountDownLatch(1);
        CountDownLatch deliverOriginal = new CountDownLatch(1);
        when(gateway.lookup("old-key", null)).thenAnswer(call -> {
            querying.countDown();
            assertTrue(deliverOriginal.await(10, TimeUnit.SECONDS));
            return new ImageProviderReply(RenderStatus.BASE_READY, picture, null, null, 0, null);
        });
        when(gateway.configuredModel()).thenReturn("model");
        when(gateway.submit(anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(new ImageProviderReply(RenderStatus.WAITING, null, null, null, 30, "新版等待领取"));
        ProductGenerationService generation = new ProductGenerationService(plans, renders, assets, bundles,
                gateway, renderer, new ImageGenerationPrompt(), null);
        MockMvc http = MockMvcBuilders.standaloneSetup(new ProductGenerationController(generation, null)).build();
        String url = "/api/imports/" + importId + "/skus/" + sku + "/generation/image-1";
        String resubmit = url + "/resubmit?version=" + version + "&attemptId=model-final&revisionId=";
        UUID revisionId = UUID.randomUUID();
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ImageRenderView> lookup = workers.submit(() -> generation.query(importId, sku, version, image.imageId()));
            try {
                assertTrue(querying.await(5, TimeUnit.SECONDS));
                http.perform(post(resubmit + revisionId)).andExpect(status().isOk())
                        .andExpect(jsonPath("$.attemptId").value(revisionId.toString()));
                http.perform(post(resubmit + revisionId)).andExpect(status().isOk());
                http.perform(post(resubmit + UUID.randomUUID())).andExpect(status().isConflict());
            } finally {
                deliverOriginal.countDown();
            }
            assertEquals(revisionId.toString(), lookup.get(5, TimeUnit.SECONDS).attemptId());
        }
        assertEquals(RenderStatus.COMPLETE, renders.read(original).status());
        Path revision = renders.revisionDirectory(directory, revisionId);
        StoredImageRender waiting = renders.read(revision);
        assertEquals(RenderStatus.WAITING, waiting.status());
        assertNotEquals("old-key", waiting.idempotencyKey());
        when(gateway.lookup(waiting.idempotencyKey(), null))
                .thenReturn(new ImageProviderReply(RenderStatus.BASE_READY, picture, null, null, 0, null));
        renders.save(revision, waiting.update(RenderStatus.WAITING, null, null, 0, waiting.message()));
        http.perform(post(url + "/query").param("version", version)).andExpect(jsonPath("$.status").value("COMPLETE"));
        // 确认框打开时看到的新版现已完成，迟到的确认须返回成图。
        http.perform(post(url + "/resubmit").param("version", version)
                        .param("attemptId", revisionId.toString()).param("revisionId", UUID.randomUUID().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETE"))
                .andExpect(jsonPath("$.attemptId").value(revisionId.toString()));
        verify(gateway).submit(anyString(), anyString(), anyString(), any(), anyString());
    }

    /** 验证自由构图、自定义图型和兼顾目标传入生图模板，并沿用有来源的标称规格。 */
    @Test
    void rendersFreeCompositionAndGroundedFacts() {
        ImageGenerationPrompt prompts = new ImageGenerationPrompt();
        ImagePlan photo = new ImagePlan("image-1", "无字摄影特写", "表达信息", "主体斜向跨过两张分区照片", PlanSourceMode.REFERENCE_GENERATION,
                "sku", List.of());
        String photoPrompt = prompts.render("红民方形坐垫", photo, List.of());
        assertTrue(photoPrompt.contains("无字摄影特写"));
        assertTrue(photoPrompt.contains(photo.composition()));
        assertTrue(photoPrompt.contains("省略附加文案"));
        assertTrue(photoPrompt.contains("水印"));
        assertFalse(photoPrompt.contains("{if("));

        ProductFact nominal = new ProductFact("product-dimensions", "本体规格长度", "21", "cm", "selected", "商品本体",
                FactStatus.CONFIRMED, List.of(new FactEvidence("skuList[0].name", "鹰嘴21cm彩钛蓝路亚钳", null)), null);
        ImagePlan size = new ImagePlan("image-4", "规格与款式", "显示规格", "展示完整轮廓", PlanSourceMode.REFERENCE_GENERATION,
                "sku", List.of(new PlanCopy(nominal.id(), "21 см")), null, List.of("DIMENSION"));
        String sizePrompt = prompts.render("鹰嘴21cm彩钛蓝路亚钳", size, List.of(nominal));
        assertTrue(sizePrompt.contains("兼顾这些表达目标：DIMENSION"));
        assertTrue(sizePrompt.contains("21 см"));
        assertTrue(sizePrompt.contains("证据标明量取的两端"));

        ProductFact cutting = new ProductFact("cut", "功能", "剪鱼线", null, "selected", "钳口", FactStatus.OBSERVED,
                List.of(new FactEvidence("sku", "剪鱼线", "右侧剪线示意图")), null);
        ImagePlan function = new ImagePlan("image-3", "操作步骤图", "展示操作方式", "局部对准剪线刃口",
                PlanSourceMode.REFERENCE_GENERATION, "sku", List.of(new PlanCopy(cutting.id(), "Резка лески")));
        String functionPrompt = prompts.render("鹰嘴21cm彩钛蓝路亚钳", function, List.of(cutting));
        assertTrue(functionPrompt.contains("功能：剪鱼线"));
        assertTrue(functionPrompt.contains("Резка лески"));
        assertTrue(functionPrompt.contains("局部对准剪线刃口"));
    }

    /** 先模拟连接丢失，收到恢复查询后只发回此前的模型成图。 */
    private static final class FakeGateway implements ImageGenerationGateway {
        private final Path directory;
        private final ImageRenderStore store;
        private final byte[] picture;
        private ImageProviderReply lookupReply;
        private String firstKey;
        private int submissions;
        private int queries;

        /**
         * 创建不发送网络请求的测试供应商。
         *
         * @param directory 真实服务写入状态的目录
         * @param store 状态持久化入口
         * @param picture 查询时返回的图像字节
         */
        private FakeGateway(Path directory, ImageRenderStore store, byte[] picture) {
            this.directory = directory;
            this.store = store;
            this.picture = picture;
        }

        /**
         * 返回稳定的测试模型名。
         *
         * @return 测试模型 ID
         */
        @Override
        public String configuredModel() {
            return "image-fixture";
        }

        /**
         * 检查进入供应商调用时幂等键已经保存，模拟连接没有完整结果。
         *
         * @param key 原操作幂等键
         * @param model 生图模型
         * @param prompt 构图、俄语和标注要求
         * @param reference 原图字节
         * @param mime 原图媒体类型
         * @return 等待恢复查询的状态
         */
        @Override
        public ImageProviderReply submit(String key, String model, String prompt, byte[] reference, String mime) {
            submissions++;
            firstKey = key;
            try {
                StoredImageRender saved = store.read(directory);
                assertEquals(key, saved.idempotencyKey());
                assertEquals(prompt, saved.prompt());
                assertTrue(prompt.contains("俄语排版"));
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
            return new ImageProviderReply(RenderStatus.WAITING, null, null, "support-id", 10, "等待原操作");
        }

        /**
         * 核对恢复仍使用同一操作，并返回供应商成图。
         *
         * @param key 要查询的幂等键
         * @param receipt 此次没有可用的领取号
         * @return 模拟的完整成图
         */
        @Override
        public ImageProviderReply lookup(String key, String receipt) {
            queries++;
            assertEquals(firstKey, key);
            if (lookupReply != null) {
                return lookupReply;
            }
            return new ImageProviderReply(RenderStatus.BASE_READY, picture, "receipt", null, 0, null);
        }
    }
}
