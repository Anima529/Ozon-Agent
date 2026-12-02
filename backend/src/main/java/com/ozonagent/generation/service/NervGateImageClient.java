package com.ozonagent.generation.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.ozonagent.generation.model.ImageProviderReply;
import com.ozonagent.generation.model.ImageProviderReply.LookupOutcome;
import com.ozonagent.generation.model.RenderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 封装 NervGate 单图生成与原操作查询协议。提交失败后由工作流决定查询时机。 */
@Component
public class NervGateImageClient implements ImageGenerationGateway {
    private static final Logger LOGGER = LoggerFactory.getLogger(NervGateImageClient.class);
    private static final long DEFAULT_RETRY_SECONDS = 10;
    private static final int MAX_RESPONSE_BYTES = 25 * 1024 * 1024;
    private static final Pattern RECEIPT = Pattern.compile("[A-Za-z0-9_-]{1,150}");

    private final URI base;
    private final String imageKey;
    private final String model;
    private final ObjectMapper mapper;
    private final RestClient client;

    /**
     * 使用单独的生图配置，禁止 HTTP 重定向携带凭证至其他地址。
     *
     * @param baseUrl 带 /v1 的生图服务地址
     * @param imageKey 生图专用 Bearer 凭证
     * @param model 默认生图模型
     * @param readTimeoutSeconds 等待供应商响应的本地超时秒数
     * @param mapper 读取供应商结构化响应
     */
    public NervGateImageClient(
            @Value("${IMAGE_BASE_URL:https://www.nervgate.com/v1}") String baseUrl,
            @Value("${IMAGE_API_KEY:}") String imageKey,
            @Value("${IMAGE_MODEL:GPT-Image-2.5-Flare}") String model,
            @Value("${IMAGE_READ_TIMEOUT_SECONDS:150}") long readTimeoutSeconds,
            ObjectMapper mapper
    ) {
        this.base = URI.create(baseUrl.strip().replaceAll("/+$", ""));
        this.imageKey = imageKey;
        this.model = model;
        this.mapper = mapper;
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(readTimeoutSeconds));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * 查询已配置的生图型号，在创建付费操作之前核对配置。
     *
     * @return 当前配置的生图型号
     */
    @Override
    public String configuredModel() {
        if (imageKey.isBlank() || model.isBlank() || base.getHost() == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "未配置 IMAGE_API_KEY 或生图接口。");
        }
        return model;
    }

    /**
     * 使用已保存的幂等键提交一次带参考图的单图请求。
     *
     * @param key 已落盘的操作幂等键
     * @param requestedModel 本次操作固定的生图模型
     * @param prompt 由单图计划渲染的成图指令
     * @param reference 本地读取的参考图字节
     * @param mime 参考图实际媒体类型
     * @return 图片字节、当前状态或可回查的等待结果
     */
    @Override
    public ImageProviderReply submit(String key, String requestedModel, String prompt, byte[] reference, String mime) {
        configuredModel();
        String dataUrl = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(reference);
        ImageRequest payload = new ImageRequest(requestedModel, prompt, "1K", "3:4", 1, "b64_json", List.of(dataUrl));
        return request(client.post().uri(endpoint("/images/generations")).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", key).body(payload), true);
    }

    /**
     * 只查询此前的操作。有领取号时使用原领取入口，其他情况按幂等键摘要查询。
     *
     * @param key 首次提交已保存的幂等键
     * @param receiptId 供应商已给出的领取号，可以为空
     * @return 该次查询的完成、失败或等待状态
     */
    @Override
    public ImageProviderReply lookup(String key, String receiptId) {
        configuredModel();
        String path = validReceipt(receiptId) ? "/images/results/" + receiptId : "/images/requests/nerv-idem-" + hash(key);
        return request(client.get().uri(endpoint(path + "?response_format=b64_json")), false);
    }

    /**
     * 执行一次网络调用。连接中断时保留原操作，禁止自动重发 POST。
     *
     * @param spec 目标已匹配的请求
     * @param submitting 是否为第一次提交，用于区分拒绝与查询失败
     * @return 规范化的图片供应商响应
     */
    private ImageProviderReply request(RestClient.RequestHeadersSpec<?> spec, boolean submitting) {
        long start = System.nanoTime();
        try {
            return spec.headers(headers -> headers.setBearerAuth(imageKey))
                    .exchange((request, response) -> parse(response, submitting));
        } catch (RestClientException error) {
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(error);
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
            String action = submitting ? "提交生图" : "查询原操作";
            LOGGER.warn("NervGate 生图通信失败，阶段={}，耗时毫秒={}，原因={}",
                    action, elapsed.toMillis(), cause.getClass().getSimpleName());
            boolean timedOut = cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException;
            String reason = timedOut ? "等待超时" : "未收到完整响应";
            return new ImageProviderReply(RenderStatus.WAITING, null, null, null, DEFAULT_RETRY_SECONDS,
                    action + reason + "。供应商可能仍在处理，工作台会继续查询原操作。",
                    submitting ? null : LookupOutcome.UNAVAILABLE);
        }
    }

    /**
     * 读取 NervGate 响应，只有拿到可解码的图片载荷才允许后续生成。
     *
     * @param response 当前 HTTP 响应
     * @param submitting 是否为第一次提交
     * @return 供应商状态、领取标识及可能的图片数据
     * @throws IOException 响应正文无法读取
     */
    private ImageProviderReply parse(ClientHttpResponse response, boolean submitting) throws IOException {
        int http = response.getStatusCode().value();
        HttpHeaders headers = response.getHeaders();
        long retryAfter = retryAfter(headers.getFirst(HttpHeaders.RETRY_AFTER));
        String support = headers.getFirst("X-Request-Id");
        byte[] body = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
        JsonNode document;
        try {
            document = body.length == 0 || body.length > MAX_RESPONSE_BYTES ? mapper.createObjectNode() : mapper.readTree(body);
        } catch (JacksonException error) {
            document = mapper.createObjectNode();
        }
        if (document == null) {
            document = mapper.createObjectNode();
        }
        String receipt = readReceipt(headers, document);
        byte[] image = imageBytes(document.path("data").path(0).path("b64_json").asString(""));
        if (http >= 200 && http < 300 && image != null) {
            return new ImageProviderReply(RenderStatus.BASE_READY, image, receipt, support, 0, null);
        }
        if (!submitting && (http == 401 || http == 403)) {
            return new ImageProviderReply(RenderStatus.UNCONFIRMED, null, receipt, support, 0,
                    "供应商拒绝查询原操作（HTTP " + http + "）。请核对当前生图密钥是否与提交时一致，再查询原操作。");
        }
        if (!submitting && http == 404) {
            return new ImageProviderReply(RenderStatus.WAITING, null, receipt, support, retryAfter,
                    "供应商暂未查到原操作，工作台会继续查询。", LookupOutcome.NOT_FOUND);
        }
        String status = document.path("status").asString("");
        boolean operationFailed = "failed".equalsIgnoreCase(status);
        if (operationFailed || submitting && (http == 400 || http == 401 || http == 403 || http == 422)) {
            String detail = failureMessage(document, http, operationFailed);
            LOGGER.warn("NervGate 生图失败，阶段={}，状态码={}，有领取号={}，说明={}",
                    submitting ? "提交" : "查询", http, receipt != null, detail);
            return new ImageProviderReply(RenderStatus.FAILED, null, receipt, support, 0, detail);
        }
        if ("needs_review".equalsIgnoreCase(status)) {
            return new ImageProviderReply(RenderStatus.NEEDS_REVIEW, null, receipt, support, 0,
                    "供应商要求核查当前操作。请保留请求编号供排查。");
        }
        LookupOutcome lookup = null;
        if (!submitting) {
            boolean processing = http == 202 || http == 200 && "processing".equalsIgnoreCase(status);
            lookup = processing ? LookupOutcome.PROCESSING : LookupOutcome.UNAVAILABLE;
        }
        return new ImageProviderReply(RenderStatus.WAITING, null, receipt, support, retryAfter,
                "等待原操作返回可用图片（HTTP " + http + "）。", lookup);
    }

    /**
     * 区分供应商任务失败与 HTTP 请求被拒，已知错误代码转为本地提示，避免显示可能包含凭证的原始正文。
     *
     * @param document 供应商响应对象
     * @param http HTTP 状态码
     * @param operationFailed 正文是否已确认生图任务失败
     * @return 可公开显示的失败说明
     */
    private String failureMessage(JsonNode document, int http, boolean operationFailed) {
        String code = document.path("error").path("code").asString(document.path("error_code").asString(""));
        String reason = switch (code.toLowerCase(Locale.ROOT)) {
            case "content_policy_violation", "safety_violation", "moderation_blocked" -> "供应商的内容审核未通过。";
            case "invalid_api_key", "permission_denied" -> "请检查生图接口密钥及模型权限。";
            case "insufficient_quota", "billing_hard_limit_reached" -> "供应商报告额度不足。";
            case "rate_limit_exceeded" -> "供应商报告请求频率超限。";
            case "invalid_image", "invalid_image_format" -> "供应商拒绝了参考图输入。";
            default -> switch (http) {
                case 401, 403 -> "请检查生图接口密钥及模型权限。";
                case 400, 422 -> "供应商未接受本次输入或请求参数。";
                default -> "供应商未提供可识别的失败原因。";
            };
        };
        String outcome = operationFailed ? "供应商已确认本次生图任务失败" : "供应商未接受本次生图请求";
        return outcome + "（HTTP " + http + "）。" + reason;
    }

    /**
     * 读取允许使用的领取号。服务商给出的链接只用于提取本接口的领取 ID。
     *
     * @param headers 响应头中的领取信息
     * @param document 供应商响应正文
     * @return 已验证的领取编号，缺失时为空并按幂等键恢复
     */
    private String readReceipt(HttpHeaders headers, JsonNode document) {
        String receipt = headers.getFirst("X-Nerv-Image-Receipt");
        if (validReceipt(receipt)) {
            return receipt;
        }
        receipt = document.path("receipt_id").asString("");
        if (validReceipt(receipt)) {
            return receipt;
        }
        String poll = headers.getFirst("X-Nerv-Image-Poll-Url");
        if (poll == null) {
            poll = document.path("poll_url").asString("");
        }
        try {
            String path = URI.create(poll).getPath();
            String prefix = base.getPath() + "/images/results/";
            if (path != null && path.startsWith(prefix)) {
                String id = path.substring(prefix.length());
                return validReceipt(id) ? id : null;
            }
        } catch (IllegalArgumentException ignored) {
            // 无法解析的领取地址交回稳定的幂等键查询入口。
        }
        return null;
    }

    /**
     * 判断某个编号能否作为单个路径段查询。
     *
     * @param text 返回的领取编号
     * @return 非空且只包含正常编号字符时为 true
     */
    private boolean validReceipt(String text) {
        return text != null && RECEIPT.matcher(text).matches();
    }

    /**
     * 解析供应商建议的查询间隔。
     *
     * @param header Retry-After 响应头，缺失时为空
     * @return 非零秒数，没有明确建议时为十秒
     */
    private long retryAfter(String header) {
        if (header != null) {
            try {
                return Math.max(1, Long.parseLong(header));
            } catch (NumberFormatException ignored) {
                // 非秒数格式回退到接口默认查询间隔。
            }
        }
        return DEFAULT_RETRY_SECONDS;
    }

    /**
     * 取回 Base64 响应中的二进制图像，文件格式由本地图像组件继续核对。
     *
     * @param encoded 响应中的图像数据
     * @return 二进制载荷，缺失或编码非法时为空
     */
    private byte[] imageBytes(String encoded) {
        if (encoded.isBlank()) {
            return null;
        }
        try {
            String value = encoded.startsWith("data:image/") ? encoded.substring(encoded.indexOf(',') + 1) : encoded;
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /**
     * 在固定服务地址下定位接口地址。
     *
     * @param path 本客户端支持的接口相对路径
     * @return 供应商请求 URI
     */
    private URI endpoint(String path) {
        return URI.create(base + path);
    }

    /**
     * 按 NervGate 恢复协议计算幂等键的 SHA-256 摘要。
     *
     * @param key 首次提交已保存的幂等键
     * @return 供应商原操作 ID 使用的小写十六进制摘要
     */
    private String hash(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.strip().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** NervGate 单图参考生成使用的 JSON 字段。 */
    private record ImageRequest(
            String model, // 生图模型
            String prompt, // 不含商品文案的底图指令
            @JsonProperty("image_size") String imageSize, // 模型支持的清晰度档位
            @JsonProperty("aspect_ratio") String aspectRatio, // 请求的竖图比例
            int n, // 单图操作固定一张
            @JsonProperty("response_format") String responseFormat, // 使用 Base64 领取结果
            List<String> image // 按顺序排列的参考图 data URI
    ) {
    }
}
