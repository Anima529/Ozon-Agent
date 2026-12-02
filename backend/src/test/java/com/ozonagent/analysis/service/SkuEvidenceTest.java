package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.planning.service.ProductPlanValidator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkuEvidenceTest {
    private static final String SKU = "selected";
    private final ObjectMapper mapper = new ObjectMapper();

    /** 覆盖不同品类、HTML 实体、全角乘号和逐轴单位，并核对本体尺寸的原始证据。 */
    @Test
    void readsDimensionsFromMultipleSkuFormats() {
        List<ProductFact> cushion = textFacts("红民（方形）&gt;30X30（4针幼儿园用）", "椅面坐垫",
                "尺寸: 40X40cm（常规）,45X45（常规）,30X30（4针幼儿园用）\n适用类型: 椅子");
        ProductFact dimensions = get(cushion, "product-dimensions");
        assertEquals(FactStatus.CONFIRMED, dimensions.status());
        assertEquals("30×30", dimensions.value());
        assertEquals("cm", dimensions.unit());
        assertEquals(List.of("skuList[0].name", "description"), dimensions.evidence().stream().map(FactEvidence::reference).toList());
        assertTrue(dimensions.evidence().getFirst().excerpt().contains("&gt;"));
        assertEquals("红民（方形）>30X30（4针幼儿园用）", get(cushion, "sku-name").value());
        assertEquals("4针幼儿园用", get(cushion, "sku-use").value());

        ProductFact mixedUnits = get(textFacts("桌旗 1m×25cm", "桌旗", "用途: 餐桌装饰"), "product-dimensions");
        assertEquals("100×25", mixedUnits.value());
        assertEquals("cm", mixedUnits.unit());
        ProductFact tray = get(textFacts("铝托盘 ２９．５＊１８＊２厘米", "铝托盘", ""), "product-dimensions");
        assertEquals(FactStatus.CONFIRMED, tray.status());
        assertEquals("29.5×18×2", tray.value());
        ProductFact bottle = get(textFacts("透明瓶 口径8公分", "玻璃瓶", ""), "product-dimensions");
        assertEquals("本体口径", bottle.attribute());
        assertEquals("8", bottle.value());
        assertEquals("cm", bottle.unit());
        ProductFact pliers = get(textFacts("鹰嘴21cm彩钛蓝路亚钳+黑色扣失手绳", "多功能路亚钳", "",
                "鹰嘴16cm彩钛蓝路亚钳", "直嘴21cm彩钛蓝路亚钳"), "product-dimensions");
        assertEquals(FactStatus.CONFIRMED, pliers.status());
        assertEquals("本体规格长度", pliers.attribute());
        assertEquals("21 см", new ProductPlanValidator().dimensionLabel(pliers, SKU));
        assertEquals("skuList[0].name", pliers.evidence().getFirst().reference());
        ProductFact straight = get(textFacts("直嘴21cm彩钛红路亚钳+黑色扣失手绳+布袋", "多功能路亚钳", "",
                "直嘴21cm彩钛红路亚钳", "鹰嘴16cm彩钛红路亚钳"), "product-dimensions");
        assertEquals("本体规格长度", straight.attribute());
        assertEquals("21 см", new ProductPlanValidator().dimensionLabel(straight, SKU));
    }

    /** 验证单位缺失、单位冲突、包装参数和无测量对象的单个数字均保留核对状态。 */
    @Test
    void neverConfirmsAmbiguousOrPackagingMeasurements() {
        ProductFact bare = get(textFacts("黑色 30×30", "置物板", "包装尺寸: 30×30cm"), "product-dimensions");
        assertEquals(FactStatus.MISSING, bare.status());
        assertEquals("30×30", bare.value());
        assertNull(bare.unit());
        ProductFact conflicting = get(textFacts("银色 30×30", "零件", "尺寸: 20×20cm，30×30，40×40mm"), "product-dimensions");
        assertEquals(FactStatus.CONFLICTING, conflicting.status());
        assertNull(conflicting.unit());
        ProductFact explicitMismatch = get(textFacts("银色 30×30cm", "零件", "产品尺寸: 30×30mm"), "product-dimensions");
        assertEquals(FactStatus.CONFLICTING, explicitMismatch.status());
        ProductFact missingAxisUnit = get(textFacts("靠垫 1m×20×30cm", "靠垫", ""), "product-dimensions");
        assertEquals(FactStatus.CONFLICTING, missingAxisUnit.status());
        ProductFact genericName = get(textFacts("21cm", "路亚钳", ""), "product-dimensions");
        assertEquals(FactStatus.MISSING, genericName.status());
        ProductFact moreThanOne = get(textFacts("路亚钳21cm 手柄6cm", "路亚钳", ""), "product-dimensions");
        assertEquals(FactStatus.MISSING, moreThanOne.status());
        ProductFact compatibility = get(textFacts("适配21cm搁板", "收纳盒", "", "适配16cm搁板"), "product-dimensions");
        assertEquals(FactStatus.MISSING, compatibility.status());
    }

    /** 验证无需人工确认即可收录观察，共用图仍需有匹配规格的证据才能用于计划。 */
    @Test
    void matchesVisibleEvidenceToTheSelectedVariant() {
        String variant = "红色折叠款";
        ProductFact detail = SkuVisualEvidence.qualify(observation("detail", "sku", "侧面结构", "合页连接",
                SKU, variant), SKU, variant);
        ProductFact operation = SkuVisualEvidence.qualify(observation("action", "detailImages-2", "使用动作", "沿合页收拢",
                null, variant), SKU, variant);
        ProductFact other = SkuVisualEvidence.qualify(observation("other", "images-3", "纹理", "编织纹样",
                null, "黄色款"), SKU, variant);
        ProductFact promotion = SkuVisualEvidence.qualify(observation("label", "sku", "宣传标注", "抗菌防水",
                SKU, variant), SKU, variant);
        assertEquals(FactStatus.OBSERVED, detail.status());
        assertEquals(SKU, operation.skuId());
        assertEquals(FactStatus.OBSERVED, other.status());
        assertNull(other.skuId());
        assertNull(other.reason());
        assertEquals(FactStatus.OBSERVED, promotion.status());

        List<ProductFact> text = textFacts(variant, "折叠置物架", "适用场景: 书房、工作台、12345");
        ProductFact scene = get(text, "product-scene");
        assertEquals("书房、工作台", scene.value());
        ProductPlanValidator validator = new ProductPlanValidator();
        Map<String, ProductFact> facts = validator.eligibleFacts(List.of(detail, operation, other, promotion, scene),
                SKU, Set.of("sku", "detailImages-2", "images-3"));
        assertTrue(facts.keySet().containsAll(Set.of("detail", "action", "product-scene")));
        assertFalse(facts.containsKey(other.id()));
        assertTrue(facts.containsKey(promotion.id()));
    }

    /** 共用图明确写出同款本体时可供套装引用，其他款或包装的标注保留为图片观察。 */
    @Test
    void matchesSharedMeasurementToTheNamedProductInABundle() {
        String baseName = "红色折叠置物架";
        String selection = baseName + "+工具包";
        ProductFact detail = new ProductFact("vision-size", "本体宽度", "45", "cm", null, baseName, FactStatus.OBSERVED,
                List.of(new FactEvidence("detailImages-2", "45cm", "右卡片两侧边缘")), null);
        ProductFact other = new ProductFact("vision-other", "本体宽度", "45", "cm", null, "蓝色折叠置物架", FactStatus.OBSERVED,
                detail.evidence(), null);
        ProductFact box = new ProductFact("vision-box", "包装宽度", "45", "cm", null, baseName, FactStatus.OBSERVED,
                detail.evidence(), null);
        assertEquals(SKU, SkuVisualEvidence.qualify(detail, SKU, selection).skuId());
        assertNull(SkuVisualEvidence.qualify(other, SKU, selection).skuId());
        assertNull(SkuVisualEvidence.qualify(box, SKU, selection).skuId());
    }

    /**
     * 构造单规格采集原文供文字提取使用。
     *
     * @param name 平台导出的规格名
     * @param title 商品标题
     * @param description 商品原始属性字段
     * @param otherNames 同商品的其他规格名
     * @return 当前规格提取出的事实列表
     */
    private List<ProductFact> textFacts(String name, String title, String description, String... otherNames) {
        ObjectNode source = mapper.createObjectNode();
        source.put("productName", title);
        source.put("description", description);
        JsonNode sku = mapper.createObjectNode().put("name", name);
        source.putArray("skuList").add(sku);
        for (String otherName : otherNames) {
            source.withArray("skuList").addObject().put("name", otherName);
        }
        return new SkuTextFacts().extract(source, 0, SKU);
    }

    /**
     * 按事实 ID 定位测试需要的提取结果。
     *
     * @param facts 当前清单
     * @param id 待查事实 ID
     * @return 选中的事实
     */
    private ProductFact get(List<ProductFact> facts, String id) {
        return facts.stream().filter(fact -> id.equals(fact.id())).findFirst().orElseThrow();
    }

    /**
     * 构造一条带可见位置的原始视觉观察。
     *
     * @param id 观察记录 ID
     * @param asset 图片素材编号
     * @param attribute 可见特征名称
     * @param value 可见特征的描述
     * @param skuId 初始已知的规格归属
     * @param subject 画面中所描述的对象
     * @return 尚未按规格核对的观察
     */
    private ProductFact observation(String id, String asset, String attribute, String value, String skuId, String subject) {
        return new ProductFact(id, attribute, value, null, skuId, subject, FactStatus.MISSING,
                List.of(new FactEvidence(asset, value, "主体右侧")), null);
    }
}
