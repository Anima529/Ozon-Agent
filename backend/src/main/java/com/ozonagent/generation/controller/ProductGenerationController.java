package com.ozonagent.generation.controller;

import com.ozonagent.generation.model.GenerationView;
import com.ozonagent.generation.model.ImageLayout;
import com.ozonagent.generation.model.ImageRenderView;
import com.ozonagent.generation.model.ImageSetArchive;
import com.ozonagent.generation.service.ImageSetExportService;
import com.ozonagent.generation.service.ProductGenerationService;
import com.ozonagent.quality.dto.ReviewIssueEditRequest;
import com.ozonagent.quality.dto.ReviewIssueChangeRequest;
import com.ozonagent.quality.model.ImageReviewReport;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.util.UUID;

/** 工作台读取生成进度、推进单图与预览产物的 HTTP 入口。 */
@RestController
@RequestMapping("/api/imports/{importId}/skus/{skuId}/generation")
public class ProductGenerationController {
    private final ProductGenerationService generation;
    private final ImageSetExportService exports;

    /**
     * 连接单图生成工作流。
     *
     * @param generation 负责执行和恢复的服务
     * @param exports 打包当前版本套图和质检证据的服务
     */
    public ProductGenerationController(ProductGenerationService generation, ImageSetExportService exports) {
        this.generation = generation;
        this.exports = exports;
    }

    /**
     * 获取当前套图所有单图的已保存状态。
     *
     * @param importId 商品导入标识
     * @param skuId 选定规格
     * @return 计划版本与单图状态列表
     * @throws IOException 计划或产物状态无法读取
     */
    @GetMapping
    public GenerationView read(@PathVariable UUID importId, @PathVariable String skuId) throws IOException {
        return generation.read(importId, skuId);
    }

    /**
     * 下载当前 SKU 的整套 PNG、套图计划与质检报告，缺图时拒绝发送不完整的压缩包。
     *
     * @param importId 当前商品的导入 ID
     * @param skuId 选定规格编号
     * @param version 工作台显示的套图计划版本
     * @param includeWarnings 是否明确下载含待处理提示的套图
     * @return ZIP 下载流及附件名称
     * @throws IOException 导出预检期间无法读取文件
     */
    @GetMapping("/download")
    public ResponseEntity<StreamingResponseBody> download(@PathVariable UUID importId, @PathVariable String skuId,
                                                          @RequestParam String version,
                                                          @RequestParam(defaultValue = "false") boolean includeWarnings)
            throws IOException {
        ImageSetArchive archive = exports.prepare(importId, skuId, version, includeWarnings);
        StreamingResponseBody body = output -> exports.write(archive, output);
        String disposition = ContentDisposition.attachment().filename(archive.fileName()).build().toString();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    /**
     * 开始或继续处理固定版本下的单图。
     *
     * @param importId 商品导入标识
     * @param skuId 选定规格
     * @param imageId 单图编号
     * @param version 工作台正在操作的计划版本
     * @param modelFinal 是否明确为历史图提交一次模型整图生成
     * @return 当前状态及可继续的时间
     * @throws IOException 计划、素材或产物读写失败
     */
    @PostMapping("/{imageId}")
    public ImageRenderView advance(@PathVariable UUID importId, @PathVariable String skuId,
                                   @PathVariable String imageId, @RequestParam String version,
                                   @RequestParam(defaultValue = "false") boolean modelFinal) throws IOException {
        return generation.advance(importId, skuId, version, imageId, modelFinal);
    }

    /**
     * 接收一次用户明确发起的单图重生成，沿用原图计划和已选规格。
     *
     * @param importId 导入标识
     * @param skuId 选中的规格
     * @param imageId 要重新生成的计划图编号
     * @param version 工作台显示的套图计划版本
     * @param attemptId 工作台提交时看到的单图操作版本
     * @param revisionId 此次点击对应的幂等操作编号
     * @return 单图新版状态及已有成图引用
     * @throws IOException 无法读取或保存版本
     */
    @PostMapping("/{imageId}/regenerate")
    public ImageRenderView regenerate(@PathVariable UUID importId, @PathVariable String skuId,
                                      @PathVariable String imageId, @RequestParam String version,
                                      @RequestParam String attemptId, @RequestParam UUID revisionId) throws IOException {
        return generation.regenerate(importId, skuId, version, imageId, attemptId, revisionId);
    }

    /**
     * 工作台用户确认可能重复计费后，替换尚无确定结果的单图操作。
     *
     * @param importId 商品导入记录
     * @param skuId 当前规格编号
     * @param imageId 要重新提交的计划图
     * @param version 当前套图计划版本
     * @param attemptId 确认提示所对应的原操作版本
     * @param revisionId 此次点击的幂等操作编号
     * @return 新版进度，或确认期间原操作已得到的结果
     * @throws IOException 素材、操作或图片无法读写
     */
    @PostMapping("/{imageId}/resubmit")
    public ImageRenderView resubmit(@PathVariable UUID importId, @PathVariable String skuId,
                                    @PathVariable String imageId, @RequestParam String version,
                                    @RequestParam String attemptId, @RequestParam UUID revisionId) throws IOException {
        return generation.resubmit(importId, skuId, version, imageId, attemptId, revisionId);
    }

    /**
     * 检查已发布的一个成图版本，默认复用已保存的质检报告。
     *
     * @param importId 导入标识
     * @param skuId 当前规格 ID
     * @param imageId 需要检查的套图单图编号
     * @param version 套图计划版本
     * @param revision 具体要检查的成图版本
     * @param retry 用户是否明确重试技术失败的审核
     * @return 审核状态或结果及具体修正建议
     * @throws IOException 无法读取本地证据或保存报告
     */
    @PostMapping("/{imageId}/review")
    public ImageReviewReport review(@PathVariable UUID importId, @PathVariable String skuId,
                                   @PathVariable String imageId, @RequestParam String version, @RequestParam String revision,
                                   @RequestParam(defaultValue = "false") boolean retry) throws IOException {
        return generation.review(importId, skuId, version, imageId, revision, retry);
    }

    /**
     * 保存一条人工质检意见，提交该条的模型原文即可恢复。
     *
     * @param importId 商品导入标识
     * @param skuId 选定规格
     * @param imageId 单图编号
     * @param index 问题在原报告中的序号，从零开始
     * @param version 工作台的套图计划版本
     * @param revision 正在查看的成图版本
     * @param edit 质检意见、修正建议及并发校对用的旧值
     * @return 对应成图的最新质检报告
     * @throws IOException 成图状态或质检记录读写失败
     */
    @PutMapping("/{imageId}/review/issues/{index}")
    public ImageReviewReport editReviewIssue(@PathVariable UUID importId, @PathVariable String skuId,
                                            @PathVariable String imageId, @PathVariable int index,
                                            @RequestParam String version, @RequestParam String revision,
                                            @RequestBody ReviewIssueEditRequest edit) throws IOException {
        return generation.editReviewIssue(importId, skuId, version, imageId, revision, index, edit);
    }

    /**
     * 按稳定编号补录、修改、删除或恢复一条质检意见。
     *
     * @param importId 商品导入标识
     * @param skuId 选定规格
     * @param imageId 计划图编号
     * @param issueId 质检问题编号
     * @param version 套图计划版本
     * @param revision 已发布成图版本
     * @param change 原报告时间及编辑前后的完整意见
     * @return 对应成图的有效质检报告
     * @throws IOException 成图或意见读写失败
     */
    @PutMapping("/{imageId}/review/entries/{issueId}")
    public ImageReviewReport changeReviewIssue(@PathVariable UUID importId, @PathVariable String skuId,
                                               @PathVariable String imageId, @PathVariable String issueId,
                                               @RequestParam String version, @RequestParam String revision,
                                               @RequestBody ReviewIssueChangeRequest change) throws IOException {
        return generation.changeReviewIssue(importId, skuId, version, imageId, revision, issueId, change);
    }

    /**
     * 查询已经存在的单图操作，供工作台自动等待。
     *
     * @param importId 商品导入标识
     * @param skuId 选定规格
     * @param imageId 单图编号
     * @param version 正在等待的计划版本
     * @return 单图当前状态和下一次查询时间
     * @throws IOException 计划、状态或产物无法读写
     */
    @PostMapping("/{imageId}/query")
    public ImageRenderView query(@PathVariable UUID importId, @PathVariable String skuId,
                                 @PathVariable String imageId, @RequestParam String version) throws IOException {
        return generation.query(importId, skuId, version, imageId);
    }

    /**
     * 复用已有底图或应用原图布局，发布单张图的修订成图。
     *
     * @param importId 导入标识
     * @param skuId 当前规格
     * @param imageId 当前单图编号
     * @param version 当前计划版本
     * @param layout 重新排版请求、裁切区域或已核对的图上标注
     * @return 新成图的发布进度
     * @throws IOException 原图或产物无法读写
     */
    @PutMapping("/{imageId}/layout")
    public ImageRenderView applyLayout(@PathVariable UUID importId, @PathVariable String skuId,
                                       @PathVariable String imageId, @RequestParam String version,
                                       @RequestBody ImageLayout layout) throws IOException {
        return generation.applyLayout(importId, skuId, version, imageId, layout);
    }

    /**
     * 提供生成时实际使用的参考图。
     *
     * @param importId 商品导入标识
     * @param skuId 选定规格
     * @param imageId 单图编号
     * @param version 工作台显示的计划版本
     * @param revision 指定成图对应的参考版本，省略时使用当前可预览版本
     * @return 可供浏览器预览的参考 PNG
     * @throws IOException 本地计划或图片无法读取
     */
    @GetMapping(value = "/{imageId}/reference", produces = MediaType.IMAGE_PNG_VALUE)
    public FileSystemResource reference(@PathVariable UUID importId, @PathVariable String skuId,
                                        @PathVariable String imageId, @RequestParam String version,
                                        @RequestParam(required = false) String revision) throws IOException {
        return new FileSystemResource(generation.artifact(importId, skuId, version, imageId, true, revision));
    }

    /**
     * 提供已成功保存的套图 PNG。
     *
     * @param importId 商品导入标识
     * @param skuId 选定规格
     * @param imageId 单图编号
     * @param version 工作台显示的计划版本
     * @param revision 指定下载版本，省略时使用当前可预览版本
     * @return 已完成的成图资源
     * @throws IOException 本地计划或图片无法读取
     */
    @GetMapping(value = "/{imageId}/output", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<FileSystemResource> output(@PathVariable UUID importId, @PathVariable String skuId,
                                     @PathVariable String imageId, @RequestParam String version,
                                     @RequestParam(required = false) String revision) throws IOException {
        FileSystemResource file = new FileSystemResource(generation.artifact(importId, skuId, version, imageId, false, revision));
        return ResponseEntity.ok().cacheControl(CacheControl.noCache()).contentType(MediaType.IMAGE_PNG).body(file);
    }

    /**
     * 返回界面可读的业务错因。
     *
     * @param error 当前规格、计划或素材不可用时的异常
     * @return 带原 HTTP 状态的问题说明
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ProblemDetail generationError(ResponseStatusException error) {
        return error.getBody();
    }
}
