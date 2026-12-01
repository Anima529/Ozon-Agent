package com.ozonagent.planning.service;

import com.ozonagent.planning.model.PlanDraft;
import com.ozonagent.reasoning.NervGateReasoningClient;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 把套图规划输入交给推理模型，并解析结构化草稿。 */
@Component
public class PlanningModelClient {
    private final NervGateReasoningClient reasoning;
    private final ObjectReader draftReader;
    private final String instructions;

    /**
     * 装载商品通用提示词并准备严格读取单个 JSON 对象。
     *
     * @param reasoning 共用推理接口
     * @param mapper 后端结构化数据解析器
     * @throws IOException 无法读取规划提示词
     */
    public PlanningModelClient(NervGateReasoningClient reasoning, ObjectMapper mapper) throws IOException {
        this.reasoning = reasoning;
        this.draftReader = mapper.readerFor(PlanDraft.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.instructions = new ClassPathResource("prompts/product-plan.txt").getContentAsString(StandardCharsets.UTF_8);
    }

    /**
     * 读取本次用于保存计划的模型 ID。
     *
     * @return 推理模型 ID，缺少配置时为空
     */
    public String configuredModel() {
        return reasoning.configuredModel();
    }

    /**
     * 请求一次完整套图草稿，并在修正请求中提供上次具体校验原因。
     *
     * @param input 当前 SKU 已核实事实和可用素材 ID 的 JSON
     * @param correction 初次请求时为空，修正时为校验失败的原因
     * @return 解析成功的套图草稿，业务规则由后续校验器应用
     */
    public PlanDraft draft(String input, String correction) {
        String userText = input;
        if (correction != null) {
            userText += "\n上次规划校验失败：" + correction + "。请修正后重新给出完整 JSON。";
        }
        String response = reasoning.complete("套图规划", instructions, userText, List.of());
        if (response == null || response.isBlank()) {
            throw new IllegalArgumentException("模型响应为空");
        }
        String json = response.strip();
        if (json.startsWith("```json") && json.endsWith("```")) {
            json = json.substring(7, json.length() - 3).strip();
        }
        try {
            return draftReader.readValue(json);
        } catch (JacksonException error) {
            throw new IllegalArgumentException("无法解析套图规划 JSON");
        }
    }
}
