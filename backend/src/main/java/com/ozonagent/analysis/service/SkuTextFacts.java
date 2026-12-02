package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 从采集原文提取无需模型即可复核的事实。 */
@Component
public class SkuTextFacts {
    private static final Pattern MATERIAL = Pattern.compile("(?m)^\\h*材质\\h*[:：]\\h*(\\S[^\\r\\n]*)");
    private static final Pattern CATEGORY = fieldPattern("产品类别|产品类型|商品类型");
    private static final Pattern USE = fieldPattern("用途|主要用途|使用方式|适用类型|适用对象");
    private static final Pattern FUNCTION = fieldPattern("功能|主要功能|商品功能|产品功能");
    private static final Pattern SCENE = fieldPattern("适用场景|使用场景|空间");
    private static final Pattern SKU_USE = Pattern.compile("[(（]([^()（）\\r\\n]+?用)[)）]");

    /**
     * 读取当前规格名称、组合项及商品属性，尺寸未核实时保留缺口。
     *
     * @param source 采集快照原始结构
     * @param skuIndex 已校验的规格在原始列表中的下标
     * @param skuId 当前选定 SKU
     * @return 规格及页面范围的事实，按顺序提供给视觉阶段和工作台
     */
    public List<ProductFact> extract(JsonNode source, int skuIndex, String skuId) {
        JsonNode row = source.path("skuList").get(skuIndex);
        String field = "name";
        String skuName = row.path(field).asString("");
        if (skuName.isBlank()) {
            field = "specDesc";
            skuName = row.path(field).asString("");
        }
        String reference = "skuList[" + skuIndex + "]." + field;
        FactEvidence skuEvidence = new FactEvidence(reference, skuName, null);
        skuName = HtmlUtils.htmlUnescape(skuName);
        List<ProductFact> facts = new ArrayList<>();
        facts.add(new ProductFact(
                "sku-name", "规格名称", skuName, null, skuId, "规格", FactStatus.CONFIRMED,
                List.of(skuEvidence), null
        ));

        // 只取选定 SKU 的组合字段，页面的颜色列表和图片可能同时展示多个 SKU。
        String[] parts = skuName.split("[+＋]");
        for (int index = 1; index < parts.length; index++) {
            String part = parts[index].strip();
            if (!part.isBlank()) {
                facts.add(new ProductFact(
                        "sku-included-" + index, "规格组合项", part, null, skuId, "套装", FactStatus.CONFIRMED,
                        List.of(skuEvidence), null
                ));
            }
        }
        String description = source.path("description").asString("");
        addMaterial(description, facts);
        facts.add(SkuDimensions.extract(skuName, description, skuId, skuEvidence));
        addUseFacts(source, description, skuName, skuId, skuEvidence, facts);
        if (!description.isBlank()) {
            facts.add(new ProductFact("page-description", "页面属性原文", "1688 商品页属性", null, null, "商品页面",
                    FactStatus.CONFIRMED, List.of(new FactEvidence("description", description, null)), null));
        }
        return facts;
    }

    /**
     * 提取商品类别和明确的适用描述。规格名的用途绑定当前款，页面字段只表示商品级语境。
     *
     * @param source 采集快照
     * @param description 页面原始属性
     * @param skuName 解码后的当前规格名
     * @param skuId 当前规格标识
     * @param skuEvidence 含完整原文的规格字段证据
     * @param facts 当前报告的文字事实列表
     */
    private void addUseFacts(JsonNode source, String description, String skuName, String skuId,
                             FactEvidence skuEvidence, List<ProductFact> facts) {
        addPageField(CATEGORY, description, "product-category", "产品类别", facts);
        addPageField(USE, description, "product-use", "适用用途", facts);
        addPageField(FUNCTION, description, "product-function", "功能", facts);
        addPageField(SCENE, description, "product-scene", "适用场景", facts);

        Matcher useInSku = SKU_USE.matcher(skuName);
        if (useInSku.find()) {
            facts.add(new ProductFact("sku-use", "规格用途", useInSku.group(1), null, skuId, "当前规格",
                    FactStatus.CONFIRMED, List.of(skuEvidence), null));
        }
        String title = source.path("productName").asString("");
        if (!title.isBlank()) {
            facts.add(new ProductFact("product-title", "商品名称", HtmlUtils.htmlUnescape(title), null, null, "商品标题",
                    FactStatus.CONFIRMED, List.of(new FactEvidence("productName", title, null)), null));
        }
    }

    /**
     * 收集带标签的页面适用描述。保留原文作为证据，去除场景字段末尾纯数字项等采集噪声。
     *
     * @param field 可提取的原始字段名
     * @param description 页面原始文本
     * @param id 本地事实 ID
     * @param attribute 工作台的字段名
     * @param facts 当前报告的文字事实列表
     */
    private void addPageField(Pattern field, String description, String id, String attribute, List<ProductFact> facts) {
        Map<String, FactEvidence> values = new LinkedHashMap<>();
        Matcher matches = field.matcher(description);
        while (matches.find()) {
            List<String> phrases = new ArrayList<>();
            for (String part : matches.group(1).split("[,，、]")) {
                String phrase = part.strip();
                if (!phrase.isBlank() && !phrase.matches("[0-9]+")) {
                    phrases.add(phrase);
                }
            }
            if (!phrases.isEmpty()) {
                String value = String.join("、", phrases);
                values.putIfAbsent(value, new FactEvidence("description", matches.group().strip(), null));
            }
        }
        if (!values.isEmpty()) {
            facts.add(new ProductFact(id, attribute, String.join("；", values.keySet()), null, null, "页面商品属性",
                    FactStatus.CONFIRMED, List.copyOf(values.values()), null));
        }
    }

    /**
     * 构造只匹配整行商品属性标签的模式，避免从其他字段或句子串取内容。
     *
     * @param labels 可接受的属性名称
     * @return 获取冒号后原始属性值的模式
     */
    private static Pattern fieldPattern(String labels) {
        return Pattern.compile("(?m)^\\h*(?:" + labels + ")\\h*[:：]\\h*(\\S[^\\r\\n]*)");
    }

    /**
     * 记录页面的明确材质属性。来自页面的多个不同值保留为冲突。
     *
     * @param description 原始商品属性文本
     * @param facts 写入当前分析报告的事实列表
     */
    private void addMaterial(String description, List<ProductFact> facts) {
        Map<String, FactEvidence> values = new LinkedHashMap<>();
        Matcher matcher = MATERIAL.matcher(description);
        while (matcher.find()) {
            values.putIfAbsent(matcher.group(1).strip(), new FactEvidence("description", matcher.group().strip(), null));
        }
        if (values.isEmpty()) {
            return;
        }
        boolean conflict = values.size() > 1;
        facts.add(new ProductFact(
                "product-material", "页面材质", conflict ? null : values.keySet().iterator().next(),
                null, null, "页面商品属性", conflict ? FactStatus.CONFLICTING : FactStatus.CONFIRMED,
                List.copyOf(values.values()), conflict ? "商品描述记录了多个不同材质，需核对适用部位。" : null
        ));
    }
}
