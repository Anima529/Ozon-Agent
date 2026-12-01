package com.ozonagent.planning;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductAnalysis;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.analysis.service.ProductAnalysisService;
import com.ozonagent.analysis.service.ProductVisionBatches;
import com.ozonagent.analysis.service.ProductVisionClient;
import com.ozonagent.analysis.service.SkuTextFacts;
import com.ozonagent.planning.controller.ProductPlanController;
import com.ozonagent.planning.model.PlanDraft;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.planning.service.PlanningModelClient;
import com.ozonagent.planning.service.ProductPlanValidator;
import com.ozonagent.planning.service.ProductPlanningService;
import com.ozonagent.product.model.ProductImageSource;
import com.ozonagent.product.model.SkuAsset;
import com.ozonagent.product.model.SkuMaterial;
import com.ozonagent.product.model.SkuMaterialBundle;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuImageDownloader;
import com.ozonagent.product.service.SkuMaterialBundleService;
import com.ozonagent.reasoning.NervGateReasoningClient;
import com.ozonagent.storage.ImagePlanStore;
import com.ozonagent.storage.ImportStore;
import com.ozonagent.storage.VisionImageCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.content.Media;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProductPlanningTest {
    private static final String SKU = "6121371301263";
    private static final String OTHER_SKU = "other-sku";
    private static final String MAIN = """
            {"type":"MAIN","objective":"突出当前款式","composition":"保留完整商品轮廓，顶部为标题留白",
             "sourceMode":"REFERENCE_GENERATION","materialId":"sku",
             "copy":[{"factId":"sku-name","text":"Бокал с рождественским венком"},
                     {"factId":"product-material","text":"Боросиликатное стекло"}]}
            """;
    private static final String DIMENSION = """
            {"type":"DIMENSION","objective":"标注本体高度","composition":"展示正面及纵向测量线",
             "sourceMode":"ORIGINAL_LAYOUT","materialId":"sku","copy":[{"factId":"product-dimensions","text":""}]}
            """;
    private static final String USE_IMAGES = """
            {"type":"FUNCTION","objective":"说明实际饮用用途","composition":"展示杯子在餐桌上的使用方式",
             "sourceMode":"ORIGINAL_LAYOUT","materialId":"sku","copy":[{"factId":"product-use","text":"Бокал для вина"}]},
            {"type":"SCENE","objective":"展示餐桌场景","composition":"保持花环杯外观，放在节日餐桌上",
             "sourceMode":"REFERENCE_GENERATION","materialId":"sku","copy":[{"factId":"product-use","text":"Для праздничной сервировки"}]}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ProductPlanValidator validator = new ProductPlanValidator();

    /**
     * 通过实际 HTTP 入口验证修正上限、事实快照和失败时保留已保存计划。
     *
     * @param runs 本次测试的运行目录
     * @throws Exception 请求执行、测试素材写入或计划读取失败
     */
    @Test
    void retriesMissingDimensionsAndRejectsUnsupportedQuantities(@TempDir Path runs) throws Exception {
        String valid = draft(MAIN, false);
        String missingHeight = draft(MAIN + "," + DIMENSION, true);
        String otherSkuQuantity = draft(MAIN.replace("product-material", "foreign-quantity"), false);
        String inventedQuantity = draft(MAIN.replace("Боросиликатное стекло", "Шесть бокалов"), false);
        StubReasoning reasoning = new StubReasoning(List.of(missingHeight, valid, otherSkuQuantity, inventedQuantity));

        ImportStore imports = new ImportStore(runs.toString());
        UUID importId = imports.save(Files.readAllBytes(Path.of("../samples/input/1071583053634.json")));
        ProductImportService parser = new ProductImportService(mapper);
        SkuImageDownloader downloader = new SkuImageDownloader();
        SkuAssetService assets = new SkuAssetService(imports, parser, downloader, mapper);
        SkuMaterialBundleService bundles = new SkuMaterialBundleService(imports, parser, assets, mapper);
        ProductVisionBatches batches = new ProductVisionBatches(
                new ProductVisionClient(mapper, reasoning), new VisionImageCache(runs.toString(), mapper), mapper, 4
        );
        ProductAnalysisService analysis = new ProductAnalysisService(
                imports, parser, assets, bundles, new SkuTextFacts(), batches, mapper
        );
        ImagePlanStore plans = new ImagePlanStore(imports, assets, mapper);
        ProductPlanningService service = new ProductPlanningService(
                analysis, assets, bundles, new PlanningModelClient(reasoning, mapper), validator, plans, mapper
        );
        MockMvc http = MockMvcBuilders.standaloneSetup(new ProductPlanController(service, plans)).build();
        String path = "/api/imports/" + importId + "/skus/" + SKU + "/plan";
        http.perform(get(path)).andExpect(status().isNotFound());
        http.perform(post(path)).andExpect(status().isNotFound());
        assertTrue(reasoning.requests.isEmpty());

        ProductAnalysis report = analysis.analyze(importId, SKU, false);
        Path root = imports.directory(importId);
        Path originalDirectory = assets.assetDirectory(importId, SKU);
        String skuKey = originalDirectory.getFileName().toString();
        Files.createDirectories(originalDirectory);
        Files.write(originalDirectory.resolve("image"), new byte[]{1});
        ProductImageSource source = new ProductImageSource("skuList[0]._skuImage", null, null);
        SkuAsset asset = new SkuAsset(report.offerId(), SKU, source.field(), null, null, 32, 32, "image/jpeg", null);
        SkuMaterial original = new SkuMaterial("sku", source, asset, null);
        SkuMaterialBundle bundle = new SkuMaterialBundle(report.offerId(), SKU, original, List.of());
        Path manifest = root.resolve("material-bundles").resolve(skuKey).resolve("manifest.json");
        Files.createDirectories(manifest.getParent());
        mapper.writeValue(manifest.toFile(), bundle);

        Path facts = root.resolve("analysis").resolve(skuKey).resolve("facts.json");
        List<ProductFact> mixed = new ArrayList<>(report.facts());
        mixed.add(new ProductFact("foreign-quantity", "组合件数", "6", "件", OTHER_SKU, "套装", FactStatus.CONFIRMED,
                List.of(new FactEvidence("skuList[2].name", "6 件套", null)), null));
        mapper.writeValue(facts.toFile(), new ProductAnalysis(report.offerId(), report.skuId(), report.skuName(),
                null, List.of(), null, 0, 0, null, null, mixed));

        http.perform(post(path))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.images[0].copy[1].text").value("Боросиликатное стекло"))
                .andExpect(jsonPath("$.facts[1].evidence[0].reference").value("description"))
                .andExpect(jsonPath("$.omissions[?(@.type == 'DIMENSION')]").isNotEmpty());
        assertEquals(2, reasoning.requests.size());
        assertFalse(reasoning.requests.getFirst().contains("product-dimensions"));
        assertFalse(reasoning.requests.getFirst().contains("foreign-quantity"));
        assertTrue(reasoning.requests.get(1).contains("DIMENSION 的文案引用了未知"));
        ProductImagePlan saved = plans.read(importId, SKU);

        http.perform(post(path))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.detail").value(containsString("文案不可自由填写参数或件数")));
        assertEquals(4, reasoning.requests.size());
        assertTrue(reasoning.requests.get(3).contains("不适用当前 SKU"));
        assertEquals(saved, plans.read(importId, SKU));
        http.perform(get(path)).andExpect(status().isOk());
        assertEquals(4, reasoning.requests.size());
    }

    /**
     * 验证仅已确认的本体尺寸可转成俄语标注，并过滤包装或冲突事实。
     */
    @Test
    void formatsOnlyConfirmedBodyDimensions() {
        ProductFact height = new ProductFact("product-dimensions", "本体高度", "19.5", "cm", SKU,
                "商品本体", FactStatus.CONFIRMED, List.of(new FactEvidence("sku", "19.5 cm", "杯底至杯口")), null);
        ProductFact packaging = new ProductFact("product-dimensions", "包装高度", "22", "cm", SKU,
                "包装", FactStatus.CONFIRMED, List.of(new FactEvidence("description", "包装高 22 cm", null)), null);
        ProductFact conflict = new ProductFact("coating", "涂层", "玻璃", null, null,
                "商品本体", FactStatus.CONFLICTING, List.of(new FactEvidence("description", "玻璃或树脂", null)), null);
        ProductFact material = new ProductFact("product-material", "材质", "高硼硅玻璃", null, null,
                "商品本体", FactStatus.CONFIRMED, List.of(new FactEvidence("description", "材质: 高硼硅玻璃", null)), null);
        ProductFact skuName = new ProductFact("sku-name", "规格名称", "花环杯", null, SKU, "规格",
                FactStatus.CONFIRMED, List.of(new FactEvidence("skuList[0].name", "花环杯", null)), null);
        ProductFact use = new ProductFact("product-use", "适用用途", "酒类", null, null, "页面商品属性",
                FactStatus.CONFIRMED, List.of(new FactEvidence("description", "适用对象: 酒类", null)), null);
        Map<String, ProductFact> validFacts = validator.eligibleFacts(
                List.of(height, conflict, skuName, material, use), SKU, Set.of("sku")
        );
        assertFalse(validFacts.containsKey(conflict.id()));
        PlanDraft proposal = mapper.readValue(draft(MAIN + "," + DIMENSION, true), PlanDraft.class);
        PlanDraft verified = validator.validate(proposal, validFacts, Set.of("sku"), SKU);
        assertEquals("19,5 см", verified.images().get(1).copy().getFirst().text());

        Map<String, ProductFact> packagingFacts = validator.eligibleFacts(
                List.of(packaging, skuName, material, use), SKU, Set.of("sku")
        );
        assertThrows(IllegalArgumentException.class, () -> validator.validate(proposal, packagingFacts, Set.of("sku"), SKU));
    }

    /**
     * 生成包含各图型去向的结构化测试草稿。
     *
     * @param images 需要出现在 images 中的一组原始 JSON 对象
     * @param includesDimension 是否提供尺寸图
     * @return 可作为供应商响应的 JSON 文本
     */
    private String draft(String images, boolean includesDimension) {
        String dimensionOmission = includesDimension ? "" : ", {\"type\":\"DIMENSION\",\"reason\":\"缺少本体尺寸\"}";
        return """
                {"images":[%s,%s],"omissions":[{"type":"DETAIL","reason":"首图已表达局部"},
                 {"type":"SELLING_POINT","reason":"首图已表达材质"}%s]}
                """.formatted(images, USE_IMAGES, dimensionOmission);
    }

    /** 逐次返回按测试顺序准备的模型结果，保留实际发送的文本供断言。 */
    private static final class StubReasoning extends NervGateReasoningClient {
        private final List<String> responses;
        private final List<String> requests = new ArrayList<>();

        /**
         * 保存测试提供的模型返回列表。
         *
         * @param responses 按请求顺序排列的响应文本
         */
        private StubReasoning(List<String> responses) {
            super("", "", "");
            this.responses = responses;
        }

        /**
         * 返回可用于检查计划落盘的替身模型名称。
         *
         * @return 测试模型标识
         */
        @Override
        public String configuredModel() {
            return "planning-test";
        }

        /**
         * 捕获实际提示词输入并模拟一次模型响应。
         *
         * @param purpose 本次请求的业务阶段
         * @param instructions 加载的通用规划提示词
         * @param userText 选定 SKU 的可用输入或修正要求
         * @param media 附件，规划阶段使用素材 ID
         * @return 本次请求对应的模拟 JSON
         */
        @Override
        public String complete(String purpose, String instructions, String userText, List<Media> media) {
            assertTrue(media.isEmpty());
            assertFalse(instructions.contains("高脚杯"));
            assertFalse(instructions.contains("毛巾"));
            String response = responses.get(requests.size());
            requests.add(userText);
            return response;
        }
    }
}
