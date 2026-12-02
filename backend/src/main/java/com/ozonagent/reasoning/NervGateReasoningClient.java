package com.ozonagent.reasoning;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 适配 NervGate 推理协议，共用连接配置和错误处理。业务步骤各自管理提示词及输出校验。 */
@Component
public class NervGateReasoningClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(NervGateReasoningClient.class);
    private static final Pattern REQUEST_ID = Pattern.compile("(?i)^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}(?=,|$)");

    private final String baseUrl;
    private final String model;
    private final Duration requestTimeout;
    private final OpenAiChatModel chatModel;

    /**
     * 从运行环境配置推理模型。未配置时仍可使用本地商品功能。
     *
     * @param baseUrl NervGate 推理地址，包含 /v1
     * @param apiKey 仅由服务端使用的请求凭证
     * @param model 推理模型 ID
     * @param requestTimeoutSeconds 单次商品分析、规划或质检请求的本地超时秒数
     */
    public NervGateReasoningClient(
            @Value("${REASONING_BASE_URL:}") String baseUrl,
            @Value("${REASONING_API_KEY:}") String apiKey,
            @Value("${REASONING_MODEL:}") String model,
            @Value("${REASONING_TIMEOUT_SECONDS:300}") long requestTimeoutSeconds
    ) {
        if (requestTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("REASONING_TIMEOUT_SECONDS 必须大于 0。");
        }
        this.baseUrl = baseUrl;
        this.model = model;
        this.requestTimeout = Duration.ofSeconds(requestTimeoutSeconds);
        if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) {
            chatModel = null;
        } else {
            OpenAiChatOptions options = OpenAiChatOptions.builder()
                    .baseUrl(baseUrl)
                    .apiKey(apiKey)
                    .model(model)
                    .maxRetries(0)
                    .timeout(requestTimeout)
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
            throw serviceFailure(error, purpose, media.size(), Duration.ofNanos(System.nanoTime() - start));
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
     * 将供应商 HTTP 错误转为可操作的提示。只读取已知错误码和标记，原始响应正文不进入日志或工作台。
     *
     * @param error 开放接口 SDK 的 HTTP 错误
     * @param purpose 本次请求的业务阶段
     * @param imageCount 请求附带的本地图片数
     * @param elapsed 请求耗时
     * @return 保留 HTTP 状态和安全原因的工作台错误
     */
    private ResponseStatusException serviceFailure(OpenAIServiceException error, String purpose, int imageCount, Duration elapsed) {
        int status = error.statusCode();
        String code = error.code().orElse("").toLowerCase(Locale.ROOT);
        String reason = switch (code) {
            case "invalid_api_key", "key_disabled", "authentication_error" -> "请检查后端读取的推理密钥是否有效。";
            case "model_access_denied", "model_permission_denied", "model_not_found" -> "请核对当前推理密钥可调用的模型和模型 ID。";
            case "group_not_allowed", "group_access_denied", "channel_not_available" -> "请核对推理密钥绑定的分组和模型渠道。";
            case "insufficient_quota", "billing_hard_limit_reached" -> "NervGate 报告推理额度不足。";
            case "ip_not_allowed", "unsupported_country_region_territory" -> "供应商限制了当前后端的网络来源。";
            default -> defaultServiceReason(error);
        };
        String requestId = null;
        for (String header : error.headers().values("X-Request-Id")) {
            Matcher identifier = REQUEST_ID.matcher(header.strip());
            if (identifier.find()) {
                requestId = identifier.group();
                break;
            }
        }
        LOGGER.warn("NervGate 推理响应失败，阶段={}，模型={}，图片数={}，耗时毫秒={}，HTTP={}，请求编号={}，说明={}",
                purpose, model, imageCount, elapsed.toMillis(), status, requestId, reason);
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "NervGate " + purpose + "请求失败（HTTP " + status + "）。" + reason);
    }

    /**
     * 供应商未给出已知错误码时，从 HTTP 状态和响应头判断下一步核对方向。
     *
     * @param error SDK 取得的供应商响应状态和响应头
     * @return 安全且保留不确定性的错误说明
     */
    private String defaultServiceReason(OpenAIServiceException error) {
        if (error.statusCode() == 403) {
            boolean challenge = error.headers().values("CF-Mitigated").stream().anyMatch("challenge"::equalsIgnoreCase);
            boolean html = error.headers().values("Content-Type").stream()
                    .anyMatch(value -> value.toLowerCase(Locale.ROOT).startsWith("text/html"));
            if (challenge || html) {
                return "收到网关网页响应，请检查后端的网络或代理，并核对供应商访问限制。";
            }
            if (isNervGateGroupRestriction(error)) {
                return "NervGate 提示当前推理密钥没有访问权限，请核对该密钥的推理分组权限。";
            }
            return "请核对后端实际加载的推理密钥、分组及模型调用权限。";
        }
        return switch (error.statusCode()) {
            case 401 -> "请检查后端读取的推理密钥是否有效。";
            case 429 -> "推理请求受到限流，请稍后重试。";
            default -> "";
        };
    }

    /**
     * 识别 NervGate 没有附错误码的密钥和分组拒绝消息，只返回匹配结果。
     *
     * @param error 本次供应商 HTTP 403 响应
     * @return 响应明确要求核对站内密钥与分组权限时为 true
     */
    private boolean isNervGateGroupRestriction(OpenAIServiceException error) {
        JsonNode body = error.body().convert(JsonNode.class);
        if (body == null) {
            return false;
        }
        String message = body.path("error").path("message").asText(body.path("message").asText(""));
        return message.contains("请检查站内密钥及分组权限");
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
            if (hasTimeoutCause(error)) {
                return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,
                        "等待 NervGate 返回" + purpose + "结果超时（本地超时设置 " + requestTimeout.toSeconds() + " 秒）。");
            }
            if (cause instanceof UnknownHostException || cause instanceof ConnectException) {
                return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "本机无法连接 NervGate，请检查网络或代理。");
            }
            return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "等待约 " + elapsed.toSeconds() + " 秒后与 NervGate 的连接中断，未收到完整响应"
                            + "（本地超时设置 " + requestTimeout.toSeconds() + " 秒）。");
        }
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "NervGate " + purpose + "请求未正常完成，请查看后端日志。");
    }

    /**
     * 沿异常链识别 HTTP 超时。SDK 可能在超时异常下面保留关闭套接字时的异常。
     *
     * @param error 本次推理请求的通信异常
     * @return 任一层报告超时时返回 true
     */
    private boolean hasTimeoutCause(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedIOException || cause instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }
}
