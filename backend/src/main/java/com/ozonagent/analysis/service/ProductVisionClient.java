package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.ImageObservation;
import com.ozonagent.analysis.model.VisionImage;
import com.ozonagent.reasoning.NervGateReasoningClient;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeType;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 通过 Spring AI 调用 NervGate 的 Chat Completions 视觉接口。 */
@Component
public class ProductVisionClient {
    private final ObjectMapper mapper;
    private final NervGateReasoningClient reasoning;
    private final String instructions;

    /**
     * 从运行配置创建视觉客户端。缺少配置时仍可使用本地文字提取。
     *
     * @param mapper 结构化输出解析器
     * @param reasoning 共用的 NervGate 推理客户端
     * @throws IOException 提示词资源无法读取
     */
    public ProductVisionClient(
            ObjectMapper mapper,
            NervGateReasoningClient reasoning
    ) throws IOException {
        this.mapper = mapper;
        this.reasoning = reasoning;
        this.instructions = new ClassPathResource("prompts/product-vision.txt")
                .getContentAsString(StandardCharsets.UTF_8);
    }

    /** 视觉模型响应根对象，包含每张输入图的观察。 */
    private record VisionResponse(
            List<ImageResult> images
    ) {
    }

    /**
     * 模型以附件序号关联一张图及其独立观察。
     *
     * @param number 附件顺序，起始值为 1
     * @param observations 图中的可见证据，没有可核对内容时为空列表
     */
    private record ImageResult(
            Integer number,
            List<ImageObservation> observations
    ) {
    }

    /**
     * 返回当前配置的真实视觉模型 ID。
     *
     * @return 模型 ID，客户端未配置时返回 null
     */
    public String configuredModel() {
        return reasoning.configuredModel();
    }

    /**
     * 描述影响视觉分析结果的服务、模型和提示词，供本地缓存比对。
     *
     * @return 当前视觉请求配置，可参与生成缓存摘要
     */
    public List<String> cacheSettings() {
        return List.of(reasoning.baseUrl(), reasoning.model(), instructions);
    }

    /**
     * 逐张读取可见证据。输出必须覆盖本批每张图片，结构不合格时仅修正一次。
     *
     * @param images 按附件顺序发送的本地图片
     * @return 按附件顺序排列的各图观察
     */
    public List<List<ImageObservation>> analyze(List<VisionImage> images) {
        if (reasoning.configuredModel() == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "视觉推理接口尚未配置。");
        }
        List<Media> media = new ArrayList<>();
        for (VisionImage image : images) {
            MimeType type = MimeType.valueOf(image.material().asset().contentType());
            media.add(new Media(type, new FileSystemResource(image.file())));
        }
        String userText = "共 " + images.size() + " 张输入图。按附件顺序从 1 编号，每张图单独给出观察。";

        try {
            return checkedResponse(reasoning.complete("视觉", instructions, userText, media), images.size());
        } catch (IllegalArgumentException error) {
            String correction = "\n上次结构校验失败：" + error.getMessage() + "。请重答完整 JSON。";
            try {
                return checkedResponse(reasoning.complete("视觉", instructions, userText + correction, media), images.size());
            } catch (IllegalArgumentException repeated) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "视觉模型两次返回无效结构或引用：" + repeated.getMessage());
            }
        }
    }

    /**
     * 校验图片序号完整且唯一，避免把漏读的图片误缓存为空观察。
     *
     * @param text 模型响应文本
     * @param imageCount 本批发送的图片数量
     * @return 按原附件顺序排列的观察列表
     */
    private List<List<ImageObservation>> checkedResponse(String text, int imageCount) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("响应为空");
        }
        String json = text.strip();
        if (json.startsWith("```json") && json.endsWith("```")) {
            json = json.substring(7, json.length() - 3).strip();
        }
        VisionResponse response;
        try {
            response = mapper.readValue(json, VisionResponse.class);
        } catch (JacksonException error) {
            throw new IllegalArgumentException("无法解析观察列表 JSON");
        }
        if (response == null || response.images() == null || response.images().size() != imageCount) {
            throw new IllegalArgumentException("必须为本批每张图片返回一项结果");
        }
        List<List<ImageObservation>> ordered = new ArrayList<>(Collections.nCopies(imageCount, null));
        for (ImageResult image : response.images()) {
            if (image == null || image.number() == null || image.number() < 1 || image.number() > imageCount) {
                throw new IllegalArgumentException("返回了超出当前附件范围的序号");
            }
            int index = image.number() - 1;
            if (ordered.get(index) != null || image.observations() == null) {
                throw new IllegalArgumentException("图片序号重复或缺少 observations 数组");
            }
            for (ImageObservation observation : image.observations()) {
                if (observation == null || blank(observation.attribute()) || blank(observation.value())
                        || blank(observation.subject()) || blank(observation.excerpt()) || blank(observation.position())) {
                    throw new IllegalArgumentException("观察缺少属性、值、描述对象、可见证据或位置");
                }
            }
            ordered.set(index, List.copyOf(image.observations()));
        }
        return List.copyOf(ordered);
    }

    /**
     * 判断输出中的必填文字是否有内容。
     *
     * @param value 结构化观察中的文字
     * @return 空值或空白文本时为 true
     */
    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
