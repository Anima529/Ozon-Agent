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
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.OmittedImageType;
import com.ozonagent.planning.model.PlanCopy;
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
import java.util.LinkedHashMap;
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
            {"type":"MAIN","objective":"突出当前款式","composition":"保留完整商品轮廓，标题置于左侧",
             "sourceMode":"REFERENCE_GENERATION","materialId":"sku",
             "copy":[{"factId":"sku-name","text":"Бокал с рождественским венком"},
                     {"factId":"product-material","text":"Боросиликатное стекло"}]}
            """;
    private static final String DIMENSION = """
            {"type":"DIMENSION","objective":"标注本体高度","composition":"展示正面及纵向测量线",
             "sourceMode":"ORIGINAL_LAYOUT","materialId":"sku","copy":[{"factId":"product-dimensions","text":""}]}
            """;
    private static final String USE_IMAGES = """
            {"type":"SCENE","objective":"展示餐桌场景","composition":"保持花环杯外观，放在节日餐桌上",
             "sourceMode":"REFERENCE_GENERATION","materialId":"sku","copy":[{"factId":"product-use","text":"Для праздничной сервировки"}]}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ProductPlanValidator validator = new ProductPlanValidator();

    /**
     * 通过实际 HTTP 入口验证证据与覆盖缺口的修正，以及失败时保留可用结果。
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
        String withOptionalNote = valid.replace("\"omissions\":[", "\"omissions\":[\"一条非结构化说明\",");
        String wrapped = "<think>先判断该款型所需的图型。</think>\n规划结果\n```JSON\n" + withOptionalNote + "\n```\n规划结束。";
        String unexplained = "{\"images\":[" + MAIN + "],\"omissions\":[]}";
        String combined = valid.replace("\"type\":\"MAIN\"", "\"type\":\"MAIN\",\"covers\":[\"DETAIL\",\"SELLING_POINT\"]");
        StubReasoning reasoning = new StubReasoning(List.of(missingHeight, wrapped, otherSkuQuantity, inventedQuantity,
                unexplained, combined, unexplained, missingHeight));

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

        http.perform(post(path))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.images[0].covers[0]").value("DETAIL"))
                .andExpect(jsonPath("$.omissions[?(@.type == 'SELLING_POINT')]").isEmpty())
                .andExpect(jsonPath("$.omissions.length()").value(2));
        assertTrue(reasoning.requests.get(5).contains("DETAIL、SELLING_POINT、FUNCTION、DIMENSION、SCENE"));

        http.perform(post(path))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.images.length()").value(1))
                .andExpect(jsonPath("$.omissions.length()").value(5))
                .andExpect(jsonPath("$.omissions[0].reason").value(containsString("模型未提供省略理由")));
        assertEquals(8, reasoning.requests.size());
    }

    /**
     * 包装说明可剥离，截断、字段类型错误及多份结果仍应给出具体提示。
     *
     * @throws IOException 无法读取规划提示词
     */
    @Test
    void distinguishesReplyFormatProblems() throws IOException {
        String valid = draft(MAIN, false).strip();
        String extraField = valid.substring(0, valid.length() - 1) + ",\"设计备注\":\"说明\"}";
        String duplicate = "```json\n" + valid + "\n```\n```JSON\n" + valid + "\n```";
        StubReasoning reasoning = new StubReasoning(List.of(
                "\uFEFF以下是规划结果\n" + extraField,
                "```\n" + valid + "\n```",
                "{\"images\":{\"type\":\"DIMENSION\",\"copy\":{\"factId\":\"sku-name\",\"text\":\"21cm\"}}}",
                "```json\n{\"images\":[{\"type\":\"MAIN\"",
                "{\"images\":[{\"type\":\"MAIN\",\"copy\":\"文案\"}]}",
                "{images:[]}",
                duplicate,
                "<think>只有思考部分"
        ));
        PlanningModelClient client = new PlanningModelClient(reasoning, mapper);
        assertEquals("MAIN", client.draft("{}", null).images().getFirst().type());
        assertEquals("MAIN", client.draft("{}", null).images().getFirst().type());
        assertEquals("21cm", client.draft("{}", null).images().getFirst().copy().getFirst().text());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> client.draft("{}", null))
                .getMessage().contains("未完整结束"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> client.draft("{}", null))
                .getMessage().contains("images[0].copy"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> client.draft("{}", null))
                .getMessage().contains("语法有误"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> client.draft("{}", null))
                .getMessage().contains("多个代码块"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> client.draft("{}", null))
                .getMessage().contains("思考段未完整结束"));
    }

    /**
     * 可选说明的格式偏差或内容冲突不应中断可执行的正式图片计划。
     *
     * @throws IOException 无法读取规划提示词
     */
    @Test
    void keepsValidImagesWhenOptionalOmissionsAreMalformed() throws IOException {
        String response = """
                {"images":[{"type":"主视觉","covers":["MAIN","细节图","DETAIL","DIMENSION"],"objective":"展示商品",
                  "composition":"展示商品外观与局部特写","materialId":"sku","copy":[]}],
                 "omissions":["省略功能图",null,{"type":"DETAIL","reason":["描述不匹配"]},
                   {"type":"细节图","reason":"局部已经进入主视觉"},
                   {"type":"主视觉","reason":"和已排图冲突"},{"type":"SCENE","reason":"缺少场景依据"},
                   {"type":"SCENE","reason":"重复说明"}]}
                """;
        StubReasoning reasoning = new StubReasoning(List.of(response));
        PlanningModelClient client = new PlanningModelClient(reasoning, mapper);
        PlanDraft plan = validator.validate(client.draft("{}", null), Map.of(), Set.of("sku"), SKU);
        assertEquals("主视觉", plan.images().getFirst().type());
        assertEquals(List.of("MAIN", "DETAIL"), plan.images().getFirst().covers());
        assertEquals(List.of(new OmittedImageType("SCENE", "缺少场景依据")), plan.omissions());
        assertEquals(1, reasoning.requests.size());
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
        ImagePlan combined = image("席间比例与造型", List.of(new PlanCopy(height.id(), "Высота — 19,5 см")));
        PlanDraft creative = validator.validate(new PlanDraft(List.of(combined), null), validFacts, Set.of("sku"), SKU);
        assertEquals("Высота — 19,5 см", creative.images().getFirst().copy().getFirst().text());
        assertEquals(List.of("DIMENSION"), creative.images().getFirst().covers());
        ImagePlan invented = image("席间比例与造型", List.of(new PlanCopy(height.id(), "Высота — 29 см")));
        assertThrows(IllegalArgumentException.class,
                () -> validator.validate(new PlanDraft(List.of(invented), null), validFacts, Set.of("sku"), SKU));

        Map<String, ProductFact> packagingFacts = validator.eligibleFacts(
                List.of(packaging, skuName, material, use), SKU, Set.of("sku")
        );
        assertThrows(IllegalArgumentException.class, () -> validator.validate(proposal, packagingFacts, Set.of("sku"), SKU));
    }

    /** 保留各部件的原图标注，屏蔽其他规格、包装、冲突与读数没有明示的尺寸。 */
    @Test
    void usesDistinctMeasurementsExplicitlyLabeledForTheSelectedSku() {
        ProductFact nominal = new ProductFact("product-dimensions", "本体规格长度", "21", "cm", SKU, "商品本体",
                FactStatus.CONFIRMED, List.of(new FactEvidence("skuList[0].name", "示例21cm", null)), null);
        ProductFact width = new ProductFact("vision-width", "手柄宽度", "6", "cm", SKU, "手柄", FactStatus.OBSERVED,
                List.of(new FactEvidence("sku", "手柄宽6cm", "手柄外缘的水平尺寸线")), null);
        ProductFact tip = new ProductFact("vision-tip", "钳嘴长度", "9", "cm", SKU, "钳嘴", FactStatus.OBSERVED,
                List.of(new FactEvidence("detailImages-1", "钳嘴长9cm", "从钳尖至钳嘴根部")), null);
        ProductFact conflict = new ProductFact("vision-width-conflict", "手柄宽度", "5.6", "cm", SKU, "手柄", FactStatus.OBSERVED,
                List.of(new FactEvidence("detailImages-1", "手柄宽5.6cm", "水平尺寸线")), null);
        ProductFact other = new ProductFact("vision-other", "钳嘴长度", "8", "cm", OTHER_SKU, "钳嘴", FactStatus.OBSERVED,
                List.of(new FactEvidence("detailImages-1", "钳嘴长8cm", "其他款的卡片")), null);
        ProductFact packageSize = new ProductFact("vision-box", "包装宽度", "12", "cm", SKU, "外盒", FactStatus.OBSERVED,
                List.of(new FactEvidence("sku", "包装宽12cm", "包装盒的尺寸线")), null);
        ProductFact inferred = new ProductFact("vision-guessed", "钳嘴宽度", "2", "cm", SKU, "钳嘴", FactStatus.OBSERVED,
                List.of(new FactEvidence("sku", "按握柄比例估算", "钳尖左侧")), null);
        Map<String, ProductFact> facts = new LinkedHashMap<>();
        for (ProductFact fact : List.of(nominal, width, tip, other, packageSize, inferred)) {
            facts.put(fact.id(), fact);
        }
        assertEquals(Map.of(nominal.id(), "21 см", width.id(), "6 см", tip.id(), "9 см"), validator.dimensionLabels(facts, SKU));
        ImagePlan size = image("DIMENSION", List.of(new PlanCopy(nominal.id(), ""), new PlanCopy(width.id(), "Ширина рукоятки — 6 см"),
                new PlanCopy(tip.id(), "Длина губок — 9 см")));
        assertEquals(List.of("21 см", "Ширина рукоятки — 6 см", "Длина губок — 9 см"),
                validator.validate(new PlanDraft(List.of(size), null), facts, Set.of("sku"), SKU).images().getFirst().copy()
                        .stream().map(PlanCopy::text).toList());
        facts.put(conflict.id(), conflict);
        assertEquals(Map.of(nominal.id(), "21 см", tip.id(), "9 см"), validator.dimensionLabels(facts, SKU));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(new PlanDraft(List.of(size), null), facts, Set.of("sku"), SKU));
    }

    /** 已知尺寸可自动规范标点与单位，只有完全一致的纯标注才自动修正事实引用。 */
    @Test
    void normalizesKnownSizesWhileRejectingUnsupportedClaims() {
        ProductFact size = new ProductFact("product-dimensions", "本体尺寸", "30×25.5", "cm", SKU,
                "商品本体", FactStatus.CONFIRMED, List.of(new FactEvidence("description", "尺寸：30×25.5 cm", null)), null);
        Map<String, ProductFact> facts = planningFacts();
        facts.put(size.id(), size);
        assertEquals(Map.of(size.id(), "30 × 25,5 см"), validator.dimensionLabels(facts, SKU));

        ImagePlan labels = image("DIMENSION", List.of(new PlanCopy(size.id(), "Размер — 30х25.5cm"),
                new PlanCopy("sku-name", "30x25.5cm")));
        PlanDraft accepted = validator.validate(new PlanDraft(List.of(labels), null), facts, Set.of("sku"), SKU);
        assertEquals(List.of(new PlanCopy(size.id(), "Размер — 30 × 25,5 см"), new PlanCopy(size.id(), "30 × 25,5 см")),
                accepted.images().getFirst().copy());
        ImagePlan detail = image("DETAIL", List.of(new PlanCopy("sku-name", "30x25.5cm")));
        assertEquals(new PlanCopy(size.id(), "30 × 25,5 см"),
                validator.validate(new PlanDraft(List.of(detail), null), facts, Set.of("sku"), SKU)
                        .images().getFirst().copy().getFirst());

        ImagePlan incorrect = image("DIMENSION", List.of(new PlanCopy(size.id(), "Размер — 30x28cm")));
        IllegalArgumentException wrongSize = assertThrows(IllegalArgumentException.class,
                () -> validator.validate(new PlanDraft(List.of(incorrect), null), facts, Set.of("sku"), SKU));
        assertTrue(wrongSize.getMessage().contains("30 × 25,5 см"));
        ImagePlan wrongSubject = image("DIMENSION", List.of(new PlanCopy("sku-name", "Длина ручки 30x25.5cm")));
        IllegalArgumentException wrongSource = assertThrows(IllegalArgumentException.class,
                () -> validator.validate(new PlanDraft(List.of(wrongSubject), null), facts, Set.of("sku"), SKU));
        assertTrue(wrongSource.getMessage().contains("第 1 条文案"));
        assertTrue(wrongSource.getMessage().contains("须引用 product-dimensions"));

        ImagePlan extra = image("DIMENSION", List.of(new PlanCopy(size.id(), "Размер — 30x25.5cm, 40 мл")));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(new PlanDraft(List.of(extra), null), facts, Set.of("sku"), SKU));
        facts.remove(size.id());
        ImagePlan unverified = image("DIMENSION", List.of(new PlanCopy("sku-name", "30x25.5cm")));
        assertThrows(IllegalArgumentException.class,
                () -> validator.validate(new PlanDraft(List.of(unverified), null), facts, Set.of("sku"), SKU));
    }

    /** 接受事实给出的牌号和件数，同时拒绝无依据的牌号、用途混用及把图片件数当成套装规格。 */
    @Test
    void acceptsOnlyParametersSupportedByTheCaptionFact() {
        Map<String, ProductFact> facts = planningFacts();
        ProductFact steel = new ProductFact("product-material", "页面材质", "420不锈钢", null, null, "页面商品属性",
                FactStatus.CONFIRMED, List.of(new FactEvidence("description", "材质：420不锈钢", null)), null);
        ProductFact bundle = new ProductFact("bundle-count", "套装件数", "2", "件", SKU, "套装", FactStatus.CONFIRMED,
                List.of(new FactEvidence("skuList[0].name", "2件套", null)), null);
        ProductFact shown = picturedFact("shown", "画面数量", "3把钳子");
        ProductFact appearance = picturedFact("appearance", "外观", "表面无斑点");
        for (ProductFact fact : List.of(steel, bundle, shown, appearance)) {
            facts.put(fact.id(), fact);
        }
        List<PlanCopy> supported = List.of(new PlanCopy(steel.id(), "Нержавеющая сталь марки 420"),
                new PlanCopy(bundle.id(), "Комплект — 2 шт."), new PlanCopy(appearance.id(), "Поверхность без пятен"));
        ImagePlan detail = image("DETAIL", supported);
        assertEquals(supported, validator.validate(new PlanDraft(List.of(detail), null), facts, Set.of("sku"), SKU)
                .images().getFirst().copy());

        List<PlanCopy> unsupported = List.of(new PlanCopy(steel.id(), "Сталь 440"), new PlanCopy(steel.id(), "Сталь 420 см"),
                new PlanCopy(steel.id(), "Сталь 420, 3 шт."), new PlanCopy("sku-name", "Сталь 420"),
                new PlanCopy(bundle.id(), "Комплект — 3 шт."), new PlanCopy(shown.id(), "В комплекте 3 шт."));
        for (PlanCopy caption : unsupported) {
            ImagePlan invalid = image("DETAIL", List.of(caption));
            assertThrows(IllegalArgumentException.class,
                    () -> validator.validate(new PlanDraft(List.of(invalid), null), facts, Set.of("sku"), SKU));
        }
    }

    /** 自定义图型可以自由安排构图、文案条数和所需功能，证据仍须来自当前 SKU。 */
    @Test
    void acceptsCustomTypesAndFlexibleCopyCounts() {
        Map<String, ProductFact> ownFacts = planningFacts();
        List<PlanCopy> functions = List.of(new PlanCopy("unhook", "Снятие крючка"), new PlanCopy("crimp", "Обжим свинцовой полоски"),
                new PlanCopy("cut", "Резка лески"), new PlanCopy("weight", "Обжим грузила"), new PlanCopy("lure", "Крепление приманки"));
        List<String> labels = List.of("取鱼钩", "紧铅皮", "剪鱼线", "压铅坠", "挂假饵");
        for (int index = 0; index < functions.size(); index++) {
            ProductFact labelled = picturedFact(functions.get(index).factId(), "功能", labels.get(index));
            ownFacts.put(labelled.id(), labelled);
        }
        ImagePlan multiple = image("操作分区图", functions);
        ImagePlan photo = image("摄影特写", List.of());
        PlanDraft checked = validator.validate(new PlanDraft(List.of(multiple, photo), null), ownFacts, Set.of("sku"), SKU);
        assertEquals("操作分区图", checked.images().getFirst().type());
        assertEquals(multiple.composition(), checked.images().getFirst().composition());
        assertEquals(5, checked.images().getFirst().copy().size());
        assertTrue(checked.images().getLast().copy().isEmpty());
        assertTrue(checked.omissions().isEmpty());
        ImagePlan selectedActions = image("操作分区图", functions.subList(0, 2));
        assertEquals(2, validator.validate(new PlanDraft(List.of(selectedActions), null), ownFacts, Set.of("sku"), SKU)
                .images().getFirst().copy().size());
    }

    /** 模型自行挑选卖点的次序，也可以只在画面中体现某条证据。 */
    @Test
    void preservesModelSelectionOfSellingPoints() {
        Map<String, ProductFact> facts = planningFacts();
        facts.put("wreath", picturedFact("wreath", "杯身装饰", "圣诞花环"));
        PlanCopy decoration = new PlanCopy("wreath", "");
        PlanCopy material = new PlanCopy("product-material", "Боросиликатное стекло");
        ImagePlan selling = image("SELLING_POINT", List.of(material, decoration));
        assertEquals(selling.copy(), validator.validate(new PlanDraft(List.of(selling), List.of()), facts, Set.of("sku"), SKU)
                .images().getFirst().copy());
    }

    /**
     * 构造通用原文事实，便于单独补充当前款图片观察。
     *
     * @return 可由测试补充的已确认事实索引
     */
    private Map<String, ProductFact> planningFacts() {
        Map<String, ProductFact> facts = new LinkedHashMap<>();
        facts.put("sku-name", new ProductFact("sku-name", "规格名称", "所选规格", null, SKU, "规格", FactStatus.CONFIRMED,
                List.of(new FactEvidence("skuList[0].name", "所选规格", null)), null));
        facts.put("product-material", new ProductFact("product-material", "材质", "高硼硅玻璃", null, null, "页面商品属性",
                FactStatus.CONFIRMED, List.of(new FactEvidence("description", "材质：高硼硅玻璃", null)), null));
        facts.put("product-use", new ProductFact("product-use", "适用用途", "酒类", null, null, "页面商品属性",
                FactStatus.CONFIRMED, List.of(new FactEvidence("description", "用途：酒类", null)), null));
        return facts;
    }

    /**
     * 构造本款原图上的逐字观察。
     *
     * @param id 当前报告中的事实 ID
     * @param attribute 观察的属性分类
     * @param value 原图可定位内容
     * @return 可自动进入规划的模型观察
     */
    private ProductFact picturedFact(String id, String attribute, String value) {
        return new ProductFact(id, attribute, value, null, SKU, "所选款式", FactStatus.OBSERVED,
                List.of(new FactEvidence("sku", value, "原图右侧")), null);
    }

    /**
     * 组装用来验证图型、文案与自由构图的单图草稿。
     *
     * @param type 单图分工
     * @param copy 文案与证据引用
     * @return 尚未分配单图 ID 的模型草稿
     */
    private ImagePlan image(String type, List<PlanCopy> copy) {
        return new ImagePlan(null, type, "展示商品", "以商品斜向切入画面，文案依照轮廓排布", null, "sku", copy);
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
                 {"type":"FUNCTION","reason":"缺少具体功能动作"},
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
