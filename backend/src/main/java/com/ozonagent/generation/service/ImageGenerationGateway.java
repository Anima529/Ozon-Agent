package com.ozonagent.generation.service;

import com.ozonagent.generation.model.ImageProviderReply;

/** 商品图像供应商的操作契约，工作流可以用离线替身验证提交与恢复。 */
public interface ImageGenerationGateway {
    /**
     * 获取可供新操作使用的生图型号。
     *
     * @return 当前配置的供应商模型 ID
     */
    String configuredModel();

    /**
     * 带参考图提交一次逻辑生图操作。
     *
     * @param key 本地已保存的幂等键
     * @param model 本次操作固定使用的模型
     * @param prompt 单张成图的内容、构图和俄语排版指令
     * @param reference 参考图完整字节
     * @param mime 参考图媒体类型
     * @return 供应商本次给出的状态和图片
     */
    ImageProviderReply submit(String key, String model, String prompt, byte[] reference, String mime);

    /**
     * 查询已提交的逻辑操作。
     *
     * @param key 首次提交的幂等键
     * @param receiptId 可用的供应商领取号，缺失时为空
     * @return 原操作当前结果
     */
    ImageProviderReply lookup(String key, String receiptId);
}
