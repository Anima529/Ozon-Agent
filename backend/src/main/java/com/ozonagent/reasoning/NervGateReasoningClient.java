package com.ozonagent.reasoning;

import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.content.Media;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;

/** 适配 NervGate 推理协议，共用连接配置和错误处理。业务步骤各自管理提示词及输出校验。 */
@Component
public class NervGateReasoningClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(NervGateReasoningClient.class);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);

    private final String baseUrl;
    private final String model;
    private final OpenAiChatModel chatModel;

    /**
     * 从运行环境配置推理模型。未配置时仍可使用本地商品功能。
     *
     * @param baseUrl NervGate 推理地址，包含 /v1
     * @param apiKey 仅由服务端使用的请求凭证
     * @param model 推理模型 ID
     */
    public NervGateReasoningClient(
            @Value("${REASONING_BASE_URL:}") String baseUrl,
            @Value("${REASONING_API_KEY:}") String apiKey,
            @Value("${REASONING_MODEL:}") String model
    ) {
        this.baseUrl = baseUrl;
        this.model = model;
        if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) {
            chatModel = null;
        } else {
            OpenAiChatOptions options = OpenAiChatOptions.builder()
                    .baseUrl(baseUrl)
                    .apiKey(apiKey)
                    .model(model)
                    .maxRetries(0)
                    .timeout(REQUEST_TIMEOUT)
                    .build();
            chatModel = OpenAiChatModel.builder().options(options).build();
        }
    }

    /**
     * 返回影响缓存复用的服务地址。
     *
     * @return 配置的地址，未配置时为空字符串
     */
    public String baseUrl() {
        return baseUrl;
    }

    /**
     * 返回影响缓存复用的模型标识。
     *
     * @return 配置的模型 ID，未配置时为空字符串
     */
    public String model() {
        return model;
    }

    /**
     * 读取当前可调用的模型。
     *
     * @return 配置完整时返回模型 ID，否则为空
     */
    public String configuredModel() {
        return chatModel == null ? null : model;
    }

    /**
     * 发送一次推理请求并返回原始文字。通信失败交给调用方展示，避免隐式重发。
     *
     * @param purpose 供诊断使用的业务阶段名称
     * @param instructions 系统提示词
     * @param userText 本次业务输入
     * @param media 需要随请求发送的本地图片，可以为空列表
     * @return 模型返回的文本，没有可读内容时返回 null
     */
    public String complete(String purpose, String instructions, String userText, List<Media> media) {
        if (chatModel == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, purpose + "推理接口尚未配置。");
        }
        UserMessage input = UserMessage.builder().text(userText).media(media).build();
        Prompt prompt = new Prompt(List.of(new SystemMessage(instructions), input));
        long start = System.nanoTime();
        try {
            Generation reply = chatModel.call(prompt).getResult();
            return reply == null ? null : reply.getOutput().getText();
        } catch (OpenAIServiceException error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "NervGate " + purpose + "请求失败（HTTP " + error.statusCode() + "）。");
        } catch (OpenAIException error) {
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(error);
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
            LOGGER.warn("NervGate 请求失败：阶段={}, 模型={}, 图片数={}, 耗时毫秒={}, 异常={}, 原因={}",
                    purpose, model, media.size(), elapsed.toMillis(),
                    error.getClass().getSimpleName(), cause.getClass().getSimpleName());
            throw requestFailure(error, cause, elapsed, purpose);
        }
    }

    /**
     * 将 SDK 异常转换为工作台可显示的错误，省略供应商响应正文与凭证。
     *
     * @param error SDK 异常
     * @param cause 最深层原因，用于区分连接和超时
     * @param elapsed 请求已用时间
     * @param purpose 本次请求的业务阶段
     * @return 可安全返回给调用方的状态异常
     */
    private ResponseStatusException requestFailure(
            OpenAIException error, Throwable cause, Duration elapsed, String purpose
    ) {
        if (error instanceof OpenAIInvalidDataException) {
            return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "NervGate 返回了无法读取的接口响应。");
        }
        if (error instanceof OpenAIIoException) {
            if (cause instanceof InterruptedIOException) {
                return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,
                        "等待 NervGate 返回" + purpose + "结果超时（本地超时设置 " + REQUEST_TIMEOUT.toSeconds() + " 秒）。");
            }
            if (cause instanceof UnknownHostException || cause instanceof ConnectException) {
                return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "本机无法连接 NervGate，请检查网络或代理。");
            }
            return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "等待约 " + elapsed.toSeconds() + " 秒后与 NervGate 的连接中断，未收到完整响应。");
        }
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "NervGate " + purpose + "请求未正常完成，请查看后端日志。");
    }
}
