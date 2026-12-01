package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.ImageObservation;
import com.ozonagent.analysis.model.VisionImage;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeType;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 通过 Spring AI 调用 NervGate 的 Chat Completions 视觉接口。 */
@Component
public class ProductVisionClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProductVisionClient.class);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);
    private final ObjectMapper mapper;
    private final String baseUrl;
    private final String model;
    private final String instructions;
    private final OpenAiChatModel chatModel;

    /**
     * 从运行配置创建视觉客户端。缺少配置时仍可使用本地文字提取。
     *
     * @param mapper 结构化输出解析器
     * @param baseUrl NervGate 接口地址，含 /v1
     * @param apiKey 服务凭证
     * @param model 用于分析规格图和详情图的模型 ID
     * @throws IOException 提示词资源无法读取
     */
    public ProductVisionClient(
            ObjectMapper mapper,
            @Value("${REASONING_BASE_URL:}") String baseUrl,
            @Value("${REASONING_API_KEY:}") String apiKey,
            @Value("${REASONING_MODEL:}") String model
    ) throws IOException {
        this.mapper = mapper;
        this.baseUrl = baseUrl;
        this.model = model;
        this.instructions = new ClassPathResource("prompts/product-vision.txt")
                .getContentAsString(StandardCharsets.UTF_8);
        if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) {
            this.chatModel = null;
        } else {
            OpenAiChatOptions options = OpenAiChatOptions.builder()
                    .baseUrl(baseUrl)
                    .apiKey(apiKey)
                    .model(model)
                    .maxRetries(0)
                    .timeout(REQUEST_TIMEOUT)
                    .build();
            this.chatModel = OpenAiChatModel.builder().options(options).build();
        }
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
        return chatModel == null ? null : model;
    }

    /**
     * 描述影响视觉分析结果的服务、模型和提示词，供本地缓存比对。
     *
     * @return 当前视觉请求配置，可参与生成缓存摘要
     */
    public List<String> cacheSettings() {
        return List.of(baseUrl, model, instructions);
    }

    /**
     * 逐张读取可见证据。输出必须覆盖本批每张图片，结构不合格时仅修正一次。
     *
     * @param images 按附件顺序发送的本地图片
     * @return 按附件顺序排列的各图观察
     */
    public List<List<ImageObservation>> analyze(List<VisionImage> images) {
        if (chatModel == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "视觉推理接口尚未配置。");
        }
        List<Media> media = new ArrayList<>();
        for (VisionImage image : images) {
            MimeType type = MimeType.valueOf(image.material().asset().contentType());
            media.add(new Media(type, new FileSystemResource(image.file())));
        }
        String userText = "共 " + images.size() + " 张输入图。按附件顺序从 1 编号，每张图单独给出观察。";

        try {
            return checkedResponse(request(userText, media), images.size());
        } catch (IllegalArgumentException error) {
            String correction = "\n上次结构校验失败：" + error.getMessage() + "。请重答完整 JSON。";
            try {
                return checkedResponse(request(userText + correction, media), images.size());
            } catch (IllegalArgumentException repeated) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "视觉模型两次返回无效结构或引用：" + repeated.getMessage());
            }
        }
    }

    /**
     * 发送一次视觉请求，仅对外返回可诊断的错误状态。
     *
     * @param userText 文字证据及附件位置说明
     * @param media 已保存的本地图片资源
     * @return 模型输出文本
     */
    private String request(String userText, List<Media> media) {
        UserMessage input = UserMessage.builder().text(userText).media(media).build();
        Prompt prompt = new Prompt(List.of(new SystemMessage(instructions), input));
        long start = System.nanoTime();
        try {
            return chatModel.call(prompt).getResult().getOutput().getText();
        } catch (OpenAIServiceException error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "NervGate 视觉请求失败（HTTP " + error.statusCode() + "）。");
        } catch (OpenAIInvalidDataException error) {
            logFailure(error, media.size(), start);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "NervGate 返回了无法读取的接口响应。");
        } catch (OpenAIIoException error) {
            Throwable cause = logFailure(error, media.size(), start);
            if (cause instanceof InterruptedIOException) {
                throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,
                        "等待 NervGate 返回视觉结果超时（本地超时设置 " + REQUEST_TIMEOUT.toSeconds() + " 秒）。");
            }
            if (cause instanceof UnknownHostException || cause instanceof ConnectException) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "本机无法连接 NervGate，请检查网络或代理。");
            }
            long elapsedSeconds = Duration.ofNanos(System.nanoTime() - start).toSeconds();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "等待约 " + elapsedSeconds + " 秒后与 NervGate 的连接中断，未收到完整响应。");
        } catch (OpenAIException error) {
            logFailure(error, media.size(), start);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "NervGate 视觉请求未正常完成，请查看后端日志。");
        }
    }

    /**
     * 记录足以区分连接、超时和响应解析问题的字段，省略凭证及请求和响应正文。
     *
     * @param error SDK 报出的异常
     * @param imageCount 当前请求的图片数
     * @param start 本次请求开始时的纳秒计时
     * @return 诊断使用的最深层异常
     */
    private Throwable logFailure(OpenAIException error, int imageCount, long start) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(error);
        long elapsed = Duration.ofNanos(System.nanoTime() - start).toMillis();
        LOGGER.warn("NervGate vision failed: model={}, images={}, elapsedMs={}, errorType={}, causeType={}",
                model, imageCount, elapsed, error.getClass().getSimpleName(), cause.getClass().getSimpleName());
        return cause;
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
