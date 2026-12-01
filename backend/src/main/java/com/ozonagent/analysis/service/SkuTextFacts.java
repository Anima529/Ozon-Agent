package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;
import org.springframework.stereotype.Component;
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
    private static final Pattern DIMENSION_IN_NAME = Pattern.compile(
            "\\d+(?:\\.\\d+)?\\s*(?:mm|cm|毫米|厘米)", Pattern.CASE_INSENSITIVE);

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
        addMaterial(source.path("description").asString(""), facts);

        boolean sizeInName = DIMENSION_IN_NAME.matcher(skuName).find();
        String dimensionReason = sizeInName
                ? "规格名称含长度字样，需确认测量对象及起止位置。"
                : "需核实选定 SKU 对应的商品本体尺寸。";
        facts.add(new ProductFact(
                "product-dimensions", "本体尺寸", null, null, skuId, "商品本体", FactStatus.MISSING,
                sizeInName ? List.of(skuEvidence) : List.of(), dimensionReason
        ));
        return facts;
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
