package com.ozonagent.generation.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.analysis.service.ImageMeasurements;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.PlanCopy;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 从已校验的单图计划渲染图像模型可以一次完成的制图指令。 */
@Component
public class ImageGenerationPrompt {
    private final PromptTemplate template = PromptTemplate.builder()
            .resource(new ClassPathResource("prompts/image-final.st"))
            .build();

    /**
     * 传递模型规划的构图、文案及相关证据。参考图由调用方一并提交。
     *
     * @param skuName 当前选定的 SKU 名称，仅用于明确款式
     * @param image 当前已校验的单图计划
     * @param facts 规划时保存的证据快照
     * @return 供应商请求使用的完整提示词
     */
    public String render(String skuName, ImagePlan image, List<ProductFact> facts) {
        List<String> copy = new ArrayList<>();
        List<String> evidence = new ArrayList<>();
        boolean hasDimension = false;
        boolean nominalLength = false;
        for (PlanCopy caption : image.copy()) {
            if (caption.text() != null && !caption.text().isBlank()) {
                copy.add(caption.text());
            }
            for (ProductFact fact : facts) {
                if (!caption.factId().equals(fact.id())) {
                    continue;
                }
                evidence.add(fact.attribute() + "：" + fact.value());
                if ("product-dimensions".equals(fact.id())) {
                    hasDimension = true;
                    nominalLength = "本体规格长度".equals(fact.attribute());
                } else if (fact.status() == FactStatus.OBSERVED && ImageMeasurements.hasExplicitLabel(fact)) {
                    hasDimension = true;
                    FactEvidence mark = fact.evidence().getFirst();
                    evidence.add(fact.subject() + " · " + mark.excerpt() + " · " + mark.position());
                }
                break;
            }
        }
        List<String> covers = image.covers() == null ? List.of() : image.covers();
        return template.render(Map.ofEntries(
                Map.entry("skuName", skuName),
                Map.entry("imageType", image.type()),
                Map.entry("covers", String.join("、", covers)),
                Map.entry("hasAdditionalGoals", !covers.isEmpty()),
                Map.entry("objective", image.objective()),
                Map.entry("composition", image.composition()),
                Map.entry("evidence", String.join("\n", evidence)),
                Map.entry("hasEvidence", !evidence.isEmpty()),
                Map.entry("hasDimension", hasDimension),
                Map.entry("nominalLength", nominalLength),
                Map.entry("approvedCopy", String.join("\n", copy)),
                Map.entry("hasCopy", !copy.isEmpty())
        ));
    }
}
