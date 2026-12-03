package com.ozonagent.planning;

import com.ozonagent.generation.model.RenderStatus;
import com.ozonagent.generation.model.StoredImageRender;
import com.ozonagent.generation.service.ProductGenerationService;
import com.ozonagent.generation.service.ImageGenerationPrompt;
import com.ozonagent.storage.ImageRenderStore;
import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductAnalysis;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.analysis.service.ProductAnalysisService;
import com.ozonagent.analysis.service.ProductVisionBatches;
import com.ozonagent.analysis.service.ProductVisionClient;
import com.ozonagent.analysis.service.SkuTextFacts;
import com.ozonagent.planning.controller.ProductPlanController;
import com.ozonagent.planning.dto.PlanEditRequest;
import com.ozonagent.planning.dto.PlanEditorState;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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
            {"type":"MAIN","objective":"让买家认出花环款并看到它适合节日餐桌",
             "composition":"借深色桌景衬出透明杯身，保持花环和杯脚清晰。短标题沿杯身旁的留白排布，材质用较小字号。",
             "sourceMode":"REFERENCE_GENERATION","materialId":"sku",
             "copy":[{"factId":"sku-name","sellingPoint":"花环装饰呼应圣诞餐桌布置","text":"Бокал с рождественским венком"},
                     {"factId":"product-material","text":"Боросиликатное стекло"}]}
            """;
    private static final String DIMENSION = """
            {"type":"DIMENSION","objective":"标注本体高度","composition":"展示正面及纵向测量线",
             "sourceMode":"ORIGINAL_LAYOUT","materialId":"sku","copy":[{"factId":"product-dimensions","text":""}]}
            """;
    private static final String USE_IMAGES = """
            {"type":"SCENE","objective":"展示餐桌场景","composition":"保持花环杯外观，放在节日餐桌上",
             "sourceMode":"REFERENCE_GENERATION","materialId":"sku","copy":[{"factId":"product-use","sellingPoint":"聚餐时可用来盛酒","text":"Для праздничной сервировки"}]}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ProductPlanValidator validator = new ProductPlanValidator();

    /**
     * 通过工作台接口验证来源重试、自由规划及人工保存、并发保护和恢复。
     *
     * @param runs 本次测试的运行目录
     * @throws Exception 请求执行、测试素材写入或计划读取失败
     */
    @Test
    void publishesEditsAndRestoresOriginalWithItsEvidence(@TempDir Path runs) throws Exception {
        String valid = draft(MAIN, false);
        String missingHeight = draft(MAIN + "," + DIMENSION, true);
        String otherSkuQuantity = draft(MAIN.replace("product-material", "foreign-quantity"), false);
        String withOptionalNote = valid.replace("\"omissions\":[", "\"omissions\":[\"一条非结构化说明\",");
        String wrapped = "<think>先判断该款型所需的图型。</think>\n规划结果\n```JSON\n" + withOptionalNote + "\n```\n规划结束。";
        String unexplained = "{\"images\":[" + MAIN + "],\"omissions\":[]}";
        StubReasoning reasoning = new StubReasoning(List.of(missingHeight, wrapped, otherSkuQuantity, otherSkuQuantity, unexplained));

        ImportStore imports = new ImportStore(runs.toString());
        UUID importId = imports.save(Files.readAllBytes(Path.of("../samples/input/1071583053634.json")));
        ProductImportService parser = new ProductImportService(mapper);
        SkuImageDownloader downloader = new SkuImageDownloader();
        SkuAssetService assets = new SkuAssetService(imports, parser, downloader, mapper);
        SkuMaterialBundleService bundles = new SkuMaterialBundleService(imports, parser, assets, mapper);
        ProductVisionBatches batches = new ProductVisionBatches(
                new ProductVisionClient(mapper, reasoning), new VisionImageCache(runs.toString(), mapper), mapper, 4, 2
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
                .andExpect(jsonPath("$.images[0].copy[0].text").value("Бокал с рождественским венком"))
                .andExpect(jsonPath("$.images[0].copy[0].sellingPoint").value("花环装饰呼应圣诞餐桌布置"))
                .andExpect(jsonPath("$.images[1].copy[0].sellingPoint").value("聚餐时可用来盛酒"))
                .andExpect(jsonPath("$.images[0].copy[1].text").value("Боросиликатное стекло"))
                .andExpect(jsonPath("$.facts[1].evidence[0].reference").value("description"))
                .andExpect(jsonPath("$.omissions[?(@.type == 'DIMENSION')]").isNotEmpty());
        assertEquals(2, reasoning.requests.size());
        assertTrue(reasoning.requests.getFirst().contains("\"unresolved\""));
        assertFalse(reasoning.requests.getFirst().contains("foreign-quantity"));
        assertTrue(reasoning.requests.get(1).contains("DIMENSION 的文案引用了未知"));
        ProductImagePlan saved = plans.read(importId, SKU);
        // 从工作台实际保存的首图核对交给生图模型的构图、逐字标题和次级说明。
        ImagePlan cover = saved.images().getFirst();
        String imagePrompt = new ImageGenerationPrompt().render(saved.skuName(), cover, saved.facts());
        assertTrue(imagePrompt.contains(cover.composition()));
        List<String> promptLines = imagePrompt.stripTrailing().lines().toList();
        assertEquals(List.of("Бокал с рождественским венком", "Боросиликатное стекло"),
                promptLines.subList(promptLines.size() - 2, promptLines.size()));
        assertFalse(imagePrompt.contains("省略附加文案"));

        http.perform(post(path)).andExpect(status().isBadGateway());
        assertEquals(saved, plans.read(importId, SKU));
        http.perform(post(path)).andExpect(status().isOk()).andExpect(jsonPath("$.omissions").isEmpty());
        assertEquals(5, reasoning.requests.size());

        PlanEditorState before = plans.editor(importId, SKU);
        ImagePlan revised = image("组合图", List.of(new PlanCopy("sku-name", "Новый заголовок", "杯身花环点缀节日餐桌")));
        PlanEditRequest edit = new PlanEditRequest(before.revision(), revised);
        String imagePath = path + "/images/" + before.plan().images().getFirst().imageId();
        String body = mapper.writeValueAsString(edit);
        http.perform(put(path + "/images/missing").contentType("application/json").content(body))
                .andExpect(status().isNotFound());
        http.perform(put(imagePath).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.modelOriginal.images[0].type").value("MAIN"));
        http.perform(put(imagePath).contentType("application/json").content(body)).andExpect(status().isConflict());
        http.perform(get(path)).andExpect(jsonPath("$.images[0].copy[0].text").value("Новый заголовок"))
                .andExpect(jsonPath("$.images[0].copy[0].sellingPoint").value("杯身花环点缀节日餐桌"));
        PlanEditorState edited = plans.editor(importId, SKU);
        PlanEditRequest broken = new PlanEditRequest(edited.revision(),
                image("细节", List.of(new PlanCopy("foreign-quantity", "123"))));
        http.perform(put(imagePath).contentType("application/json").content(mapper.writeValueAsBytes(broken)))
                .andExpect(status().isBadRequest());
        http.perform(delete(imagePath).param("revision", before.revision())).andExpect(status().isConflict());
        http.perform(delete(imagePath).param("revision", edited.revision())).andExpect(status().isOk());
        assertEquals(before.plan(), plans.read(importId, SKU));
        assertEquals(5, reasoning.requests.size());
    }

    /**
     * 从历史双图计划验证逐卡修改、恢复及其他图的成图复用。
     *
     * @param runs 隔离的历史记录目录
     * @throws IOException 读写历史样例失败
     */
    @Test
    void editsLegacyPlanAndRestoresIndividualImages(@TempDir Path runs) throws IOException {
        ImportStore imports = new ImportStore(runs.toString());
        UUID importId = imports.save(Files.readAllBytes(Path.of("../samples/input/1071583053634.json")));
        SkuAssetService assets = new SkuAssetService(imports, new ProductImportService(mapper), new SkuImageDownloader(), mapper);
        ImagePlanStore store = new ImagePlanStore(imports, assets, mapper);
        ProductImagePlan legacy = mapper.readValue(Path.of("../samples/planning/1071583053634-6121371301263.plan.json")
                .toFile(), ProductImagePlan.class);
        Path key = assets.assetDirectory(importId, legacy.skuId()).getFileName();
        Path file = imports.directory(importId).resolve("planning").resolve(key).resolve("plan.json");
        Files.createDirectories(file.getParent());
        mapper.writeValue(file.toFile(), legacy);
        ProductPlanningService service = new ProductPlanningService(null, assets, null, null, validator, store, mapper);
        PlanEditorState state = store.editor(importId, legacy.skuId());
        assertEquals(legacy, state.plan());

        ImagePlan first = legacy.images().getFirst();
        ImagePlan second = legacy.images().get(1);
        ImagePlan changedFirst = changeObjective(first, "新版第一张");
        ImagePlan changedSecond = changeObjective(second, "新版第二张");
        ImageRenderStore renders = new ImageRenderStore(imports, assets, mapper);
        ProductGenerationService generation = new ProductGenerationService(store, renders, assets, null,
                null, null, null, null);
        String skuId = legacy.skuId();
        Path secondDirectory = renders.directory(importId, skuId, renders.version(legacy), second.imageId())
                .resolve("model-final");
        renders.save(secondDirectory, new StoredImageRender(RenderStatus.COMPLETE, null, null, null,
                null, null, 0, null));
        Path originalOutput = secondDirectory.resolve("output.png");
        Files.write(originalOutput, new byte[]{1});

        PlanEditorState firstEdit = service.edit(importId, skuId, first.imageId(),
                new PlanEditRequest(state.revision(), changedFirst));
        assertEquals(second, firstEdit.plan().images().get(1));
        assertEquals(legacy.omissions(), firstEdit.plan().omissions());
        assertEquals(originalOutput, generation.artifact(importId, skuId, renders.version(firstEdit.plan()),
                second.imageId(), false));

        PlanEditorState both = service.edit(importId, skuId, second.imageId(),
                new PlanEditRequest(firstEdit.revision(), changedSecond));
        assertEquals(firstEdit.plan().images().getFirst(), both.plan().images().getFirst());
        assertEquals(RenderStatus.NOT_STARTED, generation.read(importId, skuId).images().get(1).status());
        assertEquals(legacy, both.modelOriginal());

        PlanEditorState partial = service.restore(importId, skuId, first.imageId(), both.revision());
        assertEquals(first, partial.plan().images().getFirst());
        assertEquals(both.plan().images().get(1), partial.plan().images().get(1));
        assertEquals(legacy, service.restore(importId, skuId, second.imageId(), partial.revision()).plan());
        assertEquals(originalOutput, generation.artifact(importId, skuId, renders.version(legacy),
                second.imageId(), false));
        assertEquals(legacy, new ImagePlanStore(imports, assets, mapper).read(importId, legacy.skuId()));
    }

    /**
     * 模拟编辑器只修改一张图的表达目标。
     *
     * @param source 原始单图
     * @param objective 用户填写的表达目标
     * @return 带有原图编号的编辑草稿
     */
    private ImagePlan changeObjective(ImagePlan source, String objective) {
        return new ImagePlan(source.imageId(), source.type(), objective, source.composition(), source.sourceMode(),
                source.materialId(), source.copy(), source.textPlacement(), source.covers());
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
                   {"type":"SCENE","reason":"重复说明"},{"type":"SELLING_POINT","reason":"缺少款式证据"}]}
                """;
        StubReasoning reasoning = new StubReasoning(List.of(response));
        PlanningModelClient client = new PlanningModelClient(reasoning, mapper);
        PlanDraft plan = validator.validate(client.draft("{}", null), Map.of(), Set.of("sku"));
        assertEquals("主视觉", plan.images().getFirst().type());
        assertEquals(List.of("MAIN", "细节图", "DETAIL", "DIMENSION"), plan.images().getFirst().covers());
        assertTrue(plan.omissions().contains(new OmittedImageType("SCENE", "缺少场景依据")));
        assertEquals(1, reasoning.requests.size());
    }

    /** 实采魔方的重量、约数及共用图观察均可引用，保留模型写法和商品归属。 */
    @Test
    void passesSourcedParametersAndSharedObservationsWithoutRewritingCopy() {
        ProductFact size = picturedFact("vision-sku-5", "合拢长宽高", "约 4x4x4 cm");
        ProductFact weight = picturedFact("vision-sku-3", "重量", "210克");
        ProductFact shared = new ProductFact("vision-detail-1", "表面", "蓝色", null, null, "蓝色方块",
                FactStatus.OBSERVED, List.of(new FactEvidence("detailImages-0", "蓝色表面", "中心")), null);
        ProductFact unavailable = new ProductFact("absent", "纹样", "红色", null, null, "其他图",
                FactStatus.OBSERVED, List.of(new FactEvidence("images-5", "红色纹样", "中心")), null);
        Set<String> materials = Set.of("sku", "detailImages-0");
        Map<String, ProductFact> facts = validator.eligibleFacts(List.of(size, weight, shared, unavailable), SKU, materials);
        assertFalse(facts.containsKey("absent"));
        List<PlanCopy> copy = List.of(new PlanCopy(size.id(), "Около 4 × 4 × 4 см", "合拢后体积小，便于随身携带"),
                new PlanCopy(weight.id(), "Масса — 210 г"), new PlanCopy(shared.id(), ""));
        ImagePlan design = image("规格与质感", copy);
        PlanDraft plan = validator.validate(new PlanDraft(List.of(design), List.of()), facts, materials);
        assertEquals(copy, plan.images().getFirst().copy());
        assertTrue(plan.omissions().isEmpty());
    }

    /** 自定义图型可以自由安排构图、文案条数和所需功能，证据仍须来自当前 SKU。 */
    @Test
    void acceptsCustomTypesAndFlexibleCopyCounts() {
        Map<String, ProductFact> ownFacts = planningFacts();
        List<PlanCopy> functions = List.of(new PlanCopy("unhook", "Снятие крючка", "钳口可用于取钩"), new PlanCopy("crimp", "Обжим свинцовой полоски"),
                new PlanCopy("cut", "Резка лески"), new PlanCopy("weight", "Обжим грузила"), new PlanCopy("lure", "Крепление приманки"));
        List<String> labels = List.of("取鱼钩", "紧铅皮", "剪鱼线", "压铅坠", "挂假饵");
        for (int index = 0; index < functions.size(); index++) {
            ProductFact labelled = picturedFact(functions.get(index).factId(), "功能", labels.get(index));
            ownFacts.put(labelled.id(), labelled);
        }
        ImagePlan multiple = image("操作分区图", functions);
        ImagePlan photo = image("摄影特写", List.of());
        PlanDraft checked = validator.validate(new PlanDraft(List.of(multiple, photo), null), ownFacts, Set.of("sku"));
        assertEquals("操作分区图", checked.images().getFirst().type());
        assertEquals(multiple.composition(), checked.images().getFirst().composition());
        assertEquals(5, checked.images().getFirst().copy().size());
        assertTrue(checked.images().getLast().copy().isEmpty());
        assertTrue(checked.omissions().isEmpty());
        ImagePlan selectedActions = image("操作分区图", functions.subList(0, 2));
        assertEquals(2, validator.validate(new PlanDraft(List.of(selectedActions), null), ownFacts, Set.of("sku"))
                .images().getFirst().copy().size());
    }

    /** 模型自行挑选卖点的次序，也可以只在画面中体现某条证据。 */
    @Test
    void preservesModelSelectionOfSellingPoints() {
        Map<String, ProductFact> facts = planningFacts();
        facts.put("wreath", picturedFact("wreath", "杯身装饰", "圣诞花环"));
        PlanCopy decoration = new PlanCopy("wreath", "", "花环点缀节日餐桌");
        PlanCopy material = new PlanCopy("product-material", "Боросиликатное стекло");
        ImagePlan selling = image("SELLING_POINT", List.of(material, decoration));
        assertEquals(selling.copy(), validator.validate(new PlanDraft(List.of(selling), List.of()), facts, Set.of("sku"))
                .images().getFirst().copy());
    }

    /** 验证同一张无字图可承载装饰和功能两条卖点，也允许证据不足时说明缺口。 */
    @Test
    void supportsIndependentVisualSellingPointsAndExplicitEvidenceGaps() {
        Map<String, ProductFact> facts = planningFacts();
        facts.put("fold", picturedFact("fold", "结构", "可折叠收纳"));
        facts.put("pattern", picturedFact("pattern", "纹样", "金色几何纹样"));
        List<PlanCopy> points = List.of(
                new PlanCopy("pattern", "", "金色纹样装点桌面"),
                new PlanCopy("fold", "", "用后可折叠收纳")
        );
        ImagePlan design = image("使用场景", points);
        PlanDraft checked = validator.validate(new PlanDraft(List.of(design), List.of()), facts, Set.of("sku"));
        assertEquals(points, checked.images().getFirst().copy());
        String prompt = new ImageGenerationPrompt()
                .render("当前款", checked.images().getFirst(), List.copyOf(facts.values()));
        assertTrue(prompt.contains("金色纹样装点桌面"));
        assertTrue(prompt.contains("用后可折叠收纳"));
        assertTrue(prompt.contains("省略附加文案"));

        ImagePlan neutral = image("主视觉", List.of());
        assertThrows(IllegalArgumentException.class,
                () -> validator.validate(new PlanDraft(List.of(neutral), List.of()), facts, Set.of("sku")));
        List<OmittedImageType> gaps = List.of(new OmittedImageType("SELLING_POINT", "仅有商品轮廓，缺少特点依据"));
        assertEquals(gaps, validator.validate(new PlanDraft(List.of(neutral), gaps), facts, Set.of("sku")).omissions());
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
            super("", "", "", 5);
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
