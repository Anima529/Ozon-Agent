package com.ozonagent.planning.controller;

import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.planning.dto.PlanEditRequest;
import com.ozonagent.planning.dto.PlanEditorState;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import com.ozonagent.planning.service.ProductPlanningService;
import com.ozonagent.storage.ImagePlanStore;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.UUID;

/** 工作台生成和查看选定 SKU 套图计划的 HTTP 入口。 */
@RestController
@RequestMapping("/api/imports/{importId}/skus/{skuId}/plan")
public class ProductPlanController {
    private final ProductPlanningService planning;
    private final ImagePlanStore store;

    /**
     * 连接规划流程和最近一次成功的计划。
     *
     * @param planning 套图规划服务
     * @param store 本地计划存储
     */
    public ProductPlanController(ProductPlanningService planning, ImagePlanStore store) {
        this.planning = planning;
        this.store = store;
    }

    /**
     * 根据当前规格已保存的商品事实和素材生成计划。
     *
     * @param importId 商品导入标识
     * @param skuId 用户选定的 SKU
     * @return 通过后端校验并保存的计划
     * @throws IOException 本地事实、素材清单或计划读写失败
     */
    @PostMapping
    public ProductImagePlan create(@PathVariable UUID importId, @PathVariable String skuId) throws IOException {
        return planning.create(importId, skuId);
    }

    /**
     * 读取此前的规划结果，页面还原时不调用模型。
     *
     * @param importId 商品导入标识
     * @param skuId 用户选定的 SKU
     * @return 当前规格最后一次成功的计划
     * @throws IOException 本地计划读取失败
     */
    @GetMapping
    public ProductImagePlan read(@PathVariable UUID importId, @PathVariable String skuId) throws IOException {
        return store.read(importId, skuId);
    }

    /**
     * 打开规划编辑器并提供可选事实与原稿。
     *
     * @param importId 商品导入标识
     * @param skuId 当前规格
     * @return 当前编辑状态
     * @throws IOException 本地记录读取失败
     */
    @GetMapping("/editor")
    public PlanEditorState editor(@PathVariable UUID importId, @PathVariable String skuId) throws IOException {
        return store.editor(importId, skuId);
    }

    /**
     * 保存指定图卡的规划修改。
     *
     * @param importId 商品导入标识
     * @param skuId 当前规格
     * @param imageId 被编辑的单图编号
     * @param request 编辑器提交的草稿和版本
     * @return 保存后的编辑状态
     * @throws IOException 本地记录读写失败
     */
    @PutMapping("/images/{imageId}")
    public PlanEditorState edit(@PathVariable UUID importId, @PathVariable String skuId,
                                @PathVariable String imageId, @RequestBody PlanEditRequest request) throws IOException {
        return planning.edit(importId, skuId, imageId, request);
    }

    /**
     * 只将指定图卡恢复为本轮模型原文。
     *
     * @param importId 商品导入标识
     * @param skuId 当前规格
     * @param imageId 被还原的单图编号
     * @param revision 页面显示的编辑版本
     * @return 恢复模型原稿后的编辑状态
     * @throws IOException 本地记录读写失败
     */
    @DeleteMapping("/images/{imageId}")
    public PlanEditorState restore(@PathVariable UUID importId, @PathVariable String skuId,
                                   @PathVariable String imageId, @RequestParam String revision) throws IOException {
        return planning.restore(importId, skuId, imageId, revision);
    }

    /**
     * 向工作台返回前置条件缺失、供应商故障或规划校验失败的原因。
     *
     * @param error 具备安全诊断内容的业务异常
     * @return 与异常 HTTP 状态一致的问题详情
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ProblemDetail planError(ResponseStatusException error) {
        return error.getBody();
    }
}
