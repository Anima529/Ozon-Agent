package com.ozonagent.analysis.controller;

import com.ozonagent.analysis.model.ProductAnalysis;
import com.ozonagent.analysis.service.ProductAnalysisService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** 供工作台提取并查看选定规格的商品事实。 */
@RestController
@RequestMapping("/api/imports/{importId}/skus/{skuId}/analysis")
public class ProductAnalysisController {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProductAnalysisController.class);
    private final ProductAnalysisService service;

    /**
     * 将事实提取及报告读写交给商品理解服务。
     *
     * @param service 商品理解服务
     */
    public ProductAnalysisController(ProductAnalysisService service) {
        this.service = service;
    }

    /**
     * 按当前规格提取事实，仅在显式开启时调用视觉模型。
     *
     * @param importId 导入记录标识
     * @param skuId 当前选定规格
     * @param vision 是否包含视觉分析，优先复用相同图片的观察
     * @return 含来源和待核实项的报告
     * @throws IOException 本地报告或采集数据无法读写
     */
    @PostMapping
    public ProductAnalysis analyze(
            @PathVariable UUID importId,
            @PathVariable String skuId,
            @RequestParam(defaultValue = "false") boolean vision
    ) throws IOException {
        return service.analyze(importId, skuId, vision);
    }

    /**
     * 启动视觉分析，通过同一个事件流发送缓存命中、每批结果和最终报告。
     *
     * @param importId 导入记录标识
     * @param skuId 当前选定规格
     * @return 当前分析的服务端发送事件流
     */
    @PostMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable UUID importId, @PathVariable String skuId) {
        // 单批有供应商超时。一轮可包含多批，连接随分析完成或浏览器关闭而结束。
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean open = new AtomicBoolean(true);
        emitter.onCompletion(() -> open.set(false));
        emitter.onError(error -> open.set(false));
        Thread.startVirtualThread(() -> runStream(importId, skuId, emitter, open));
        return emitter;
    }

    /**
     * 执行本轮分析，失败时保留已发送的结果和本地缓存。
     *
     * @param importId 导入记录标识
     * @param skuId 当前选定规格
     * @param emitter 用于回传报告的事件流
     * @param open 当前浏览器连接是否仍可写入
     */
    private void runStream(UUID importId, String skuId, SseEmitter emitter, AtomicBoolean open) {
        try {
            ProductAnalysis report = service.analyze(importId, skuId, true,
                    progress -> publish(emitter, open, "progress", progress));
            publish(emitter, open, "complete", report);
        } catch (ResponseStatusException error) {
            publish(emitter, open, "failure", Map.of("message", error.getReason()));
        } catch (IOException | RuntimeException error) {
            LOGGER.warn("商品事实分析失败，导入={}, SKU={}, 异常类型={}",
                    importId, skuId, error.getClass().getSimpleName());
            publish(emitter, open, "failure", Map.of("message", "商品理解未完成，请查看后端日志。"));
        } finally {
            if (open.getAndSet(false)) {
                emitter.complete();
            }
        }
    }

    /**
     * 仅向仍连接的工作台发送事件。浏览器断开后，进行中的分析继续保存结果。
     *
     * @param emitter 当前分析的事件流
     * @param open 共享的连接状态
     * @param name 前端用来区分进度、完成和失败的事件名
     * @param payload 事实报告或失败信息
     */
    private void publish(SseEmitter emitter, AtomicBoolean open, String name, Object payload) {
        if (!open.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name(name).data(payload, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException disconnected) {
            open.set(false);
        }
    }

    /**
     * 读取已保存的商品事实，供切换规格时恢复展示。
     *
     * @param importId 导入记录标识
     * @param skuId 当前选定规格
     * @return 最近一次成功保存的分析报告
     * @throws IOException 本地报告读取失败
     */
    @GetMapping
    public ProductAnalysis read(@PathVariable UUID importId, @PathVariable String skuId) throws IOException {
        return service.read(importId, skuId);
    }

    /**
     * 向工作台返回商品理解失败原因，保留对应 HTTP 状态。
     *
     * @param error 商品或模型不能继续处理时的异常
     * @return 供用户核对或重试的错误响应
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> analysisError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode())
                .body(Map.of("message", error.getReason()));
    }
}
