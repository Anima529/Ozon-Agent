package com.ozonagent.planning.service;

import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.OmittedImageType;
import com.ozonagent.planning.model.PlanDraft;
import com.ozonagent.reasoning.NervGateReasoningClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.UnexpectedEndOfInputException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 把套图规划输入交给推理模型，并解析结构化草稿。 */
@Component
public class PlanningModelClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(PlanningModelClient.class);
    private static final Pattern THINK_PREFIX = Pattern.compile("(?is)\\A<think>.*?</think>\\s*");
    private static final Pattern JSON_FENCE = Pattern.compile("(?ims)^\\h*```(?:\\h*json)?\\h*\\R(.*?)^\\h*```\\h*(?=\\R|\\z)");
    private static final Pattern OPEN_JSON_FENCE = Pattern.compile("(?i)\\A\\h*```(?:\\h*json)?\\h*\\R");
    private static final Pattern OBJECT_LINE = Pattern.compile("(?m)^\\h*(?=\\{)");
    private static final Set<String> RESPONSE_FIELDS = Set.of("images", "omissions", "imageId", "type", "objective", "composition",
            "sourceMode", "materialId", "copy", "factId", "text", "sellingPoint", "reason", "textPlacement", "covers");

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
        this.draftReader = mapper.readerFor(ModelDraft.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
                .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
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
            userText += "\n上次规划无法使用：" + correction + "。请修正后只返回一个完整 JSON 对象。";
        }
        String response = reasoning.complete("套图规划", instructions, userText, List.of());
        if (response == null || response.isBlank()) {
            throw new IllegalArgumentException("模型响应为空");
        }
        String json = extractJson(response);
        try {
            ModelDraft draft = draftReader.readValue(json);
            if (draft == null) {
                throw new IllegalArgumentException("模型返回的规划 JSON 顶层须为对象");
            }
            return new PlanDraft(draft.images(), readOmissions(draft.omissions()));
        } catch (JacksonException error) {
            TokenStreamLocation location = error.getLocation();
            String reason = parseFailure(error);
            LOGGER.warn("套图规划回复解析失败，异常类型={}，回复字符数={}，行={}，列={}，原因={}", error.getClass().getSimpleName(),
                    response.length(), location == null ? -1 : location.getLineNr(), location == null ? -1 : location.getColumnNr(), reason);
            throw new IllegalArgumentException(reason);
        }
    }

    /**
     * 保留含图型与原因的取舍说明。可选字段的格式偏差由本方法吸收，正式图片仍由规划校验器检查。
     *
     * @param value 模型回复中的省略说明，可为空、对象或对象数组
     * @return 格式可读的省略说明
     */
    private List<OmittedImageType> readOmissions(JsonNode value) {
        if (value == null || value.isNull()) {
            return List.of();
        }
        Iterable<JsonNode> entries = value.isArray() ? value : List.of(value);
        List<OmittedImageType> omissions = new ArrayList<>();
        int skipped = 0;
        for (JsonNode entry : entries) {
            JsonNode type = entry.path("type");
            JsonNode reason = entry.path("reason");
            if (type.isString() && reason.isString()) {
                String label = type.asString().strip();
                String explanation = reason.asString().strip();
                if (!label.isEmpty() && !explanation.isEmpty()) {
                    omissions.add(new OmittedImageType(label, explanation));
                    continue;
                }
            }
            skipped++;
        }
        if (skipped > 0) {
            LOGGER.debug("套图规划已忽略格式异常的可选省略说明，数量={}", skipped);
        }
        return List.copyOf(omissions);
    }

    /**
     * 剥离回复外层的思考区或代码围栏，保留 JSON 解析器对对象内部和尾部的严格校验。
     *
     * @param response 模型返回的完整文字
     * @return 提取出的规划内容
     */
    private String extractJson(String response) {
        String content = response.strip();
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1).stripLeading();
        }
        content = THINK_PREFIX.matcher(content).replaceFirst("").stripLeading();
        if (content.regionMatches(true, 0, "<think>", 0, "<think>".length())) {
            throw new IllegalArgumentException("模型的思考段未完整结束，未收到规划 JSON");
        }
        if (content.startsWith("{") || content.startsWith("[")) {
            return content;
        }
        Matcher fence = JSON_FENCE.matcher(content);
        if (fence.find()) {
            String enclosed = fence.group(1).strip();
            if (fence.find()) {
                throw new IllegalArgumentException("模型返回了多个代码块，请只提供一个规划 JSON 对象");
            }
            return enclosed;
        }
        Matcher openingFence = OPEN_JSON_FENCE.matcher(content);
        if (openingFence.find()) {
            return content.substring(openingFence.end()).strip();
        }
        Matcher objectLine = OBJECT_LINE.matcher(content);
        if (objectLine.find()) {
            return content.substring(objectLine.end()).strip();
        }
        return content;
    }

    /**
     * 区分未完成的 JSON、语法错误和结构不匹配，字段路径只使用协议内名称。
     *
     * @param error 解析失败的具体异常
     * @return 工作台可展示并可用于模型修正的原因
     */
    private String parseFailure(JacksonException error) {
        if (error instanceof UnexpectedEndOfInputException) {
            return "模型返回的规划 JSON 未完整结束";
        }
        if (error instanceof DatabindException) {
            StringBuilder path = new StringBuilder();
            for (JacksonException.Reference reference : error.getPath()) {
                String property = reference.getPropertyName();
                if (property != null && RESPONSE_FIELDS.contains(property)) {
                    if (!path.isEmpty()) {
                        path.append('.');
                    }
                    path.append(property);
                } else if (reference.getIndex() >= 0) {
                    path.append('[').append(reference.getIndex()).append(']');
                }
            }
            return path.isEmpty() ? "模型返回的规划 JSON 结构不符合接口要求" : "模型返回的规划 JSON 中 " + path + " 格式不正确";
        }
        return "模型返回的规划 JSON 语法有误";
    }

    /** 模型的原始数据契约。正式图片按结构解析，可选说明单独提取。 */
    private record ModelDraft(
            List<ImagePlan> images, // 正式图片计划
            JsonNode omissions // 模型回复中的可选说明，可能含不完整条目
    ) {
    }
}
