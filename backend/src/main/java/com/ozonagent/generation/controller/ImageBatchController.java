package com.ozonagent.generation.controller;

import com.ozonagent.generation.model.ImageBatchAction;
import com.ozonagent.generation.service.ImageBatchService;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** 一个浏览器连接接收整批图片的生图和质检进度。 */
@RestController
@RequestMapping("/api/imports/{importId}/skus/{skuId}/generation")
public class ImageBatchController {
    private final ImageBatchService batches;

    /**
     * 接入按图片并行执行的套图流程。
     *
     * @param batches 负责检查本批选图并分发任务的服务
     */
    public ImageBatchController(ImageBatchService batches) {
        this.batches = batches;
    }

    /**
     * 提交已选的单图并返回事件流，断开浏览器后已接受的操作继续保存结果。
     *
     * @param importId 商品导入标识
     * @param skuId 当前选定规格
     * @param version 当前计划版本
     * @param action 批量首次生成、查询或自动质检
     * @param imageIds 本次提交的单图编号
     * @return 按实际完成顺序发送的进度流
     * @throws IOException 无法读取已保存的计划或进度
     */
    @PostMapping(path = "/batch", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter batch(@PathVariable UUID importId, @PathVariable String skuId, @RequestParam String version,
                            @RequestParam ImageBatchAction action, @RequestBody List<String> imageIds) throws IOException {
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean open = new AtomicBoolean(true);
        emitter.onCompletion(() -> open.set(false));
        emitter.onError(error -> open.set(false));
        batches.start(importId, skuId, version, action, imageIds,
                update -> send(emitter, open, "image", update),
                () -> {
                    send(emitter, open, "complete", true);
                    emitter.complete();
                });
        return emitter;
    }

    /**
     * 在接收整批操作前将过期版本或选图错误返回给工作台。
     *
     * @param error 计划与选图检查产生的业务异常
     * @return 保留 HTTP 状态和原因的错误信息
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ProblemDetail batchError(ResponseStatusException error) {
        return error.getBody();
    }

    /**
     * 向同一个工作台发送完整事件，浏览器断开后停止写流。
     *
     * @param emitter 当前批次的连接
     * @param open 连接是否可写
     * @param name 单图进度或批次结束事件名
     * @param payload 本次事件的数据
     */
    private void send(SseEmitter emitter, AtomicBoolean open, String name, Object payload) {
        if (open.get()) {
            try {
                emitter.send(SseEmitter.event().name(name).data(payload, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException disconnected) {
                open.set(false);
            }
        }
    }
}
