package com.ozonagent.generation.model;

/** 本地保存的单图操作，恢复时沿用同一供应商标识。 */
public record StoredImageRender(
        RenderStatus status, // 生图、排版或已完成状态
        String idempotencyKey, // 本地排版为空，付费调用前持久化
        String model, // 生成底图时使用的模型
        String prompt, // 提交生图时使用的构图指令
        String receiptId, // NervGate 回传的领取编号，仅在服务端使用
        String supportId, // 首次取得的供应商 X-Request-Id，避免被查询响应覆盖
        long nextCheckAt, // 再次查询原操作的 Unix 毫秒
        String message, // 最近一次操作的可展示状态说明
        ImageLayout layout, // 当前成图使用的可选原图布局
        Long missingSince // 连续查询找不到原操作的起点，旧记录为空
) {
    /**
     * 创建沿用默认排版的单图记录。
     *
     * @param status 当前步骤状态
     * @param idempotencyKey 付费操作的幂等键
     * @param model 生图模型
     * @param prompt 底图构图指令
     * @param receiptId 供应商领取号
     * @param supportId 供应商排查编号
     * @param nextCheckAt 下一次可查询时间
     * @param message 可显示的操作说明
     */
    public StoredImageRender(RenderStatus status, String idempotencyKey, String model, String prompt,
                             String receiptId, String supportId, long nextCheckAt, String message) {
        this(status, idempotencyKey, model, prompt, receiptId, supportId, nextCheckAt, message, null, null);
    }

    /**
     * 更新执行状态，同时保留原始提交凭证和构图。
     *
     * @param status 当前进度
     * @param receiptId 本次得到的新领取编号，可以为空
     * @param supportId 本次得到的新排查编号，可以为空
     * @param nextCheckAt 下一次可查询时间
     * @param message 供工作台展示的状态说明
     * @return 更新后的单图状态
     */
    public StoredImageRender update(RenderStatus status, String receiptId, String supportId, long nextCheckAt, String message) {
        return update(status, receiptId, supportId, nextCheckAt, message, null);
    }

    /**
     * 更新生图状态和连续查询不到的起点，以便刷新或重启后沿用原操作和等待进度。
     *
     * @param status 本次确认的状态
     * @param receiptId 本次获得的领取号，可以为空
     * @param supportId 本次供应商排查编号，首次编号已保存时沿用原值
     * @param nextCheckAt 可再次查询的 Unix 毫秒
     * @param message 可显示的进度或失败说明
     * @param missingSince 第一次连续收到 404 的 Unix 毫秒，当前可查时为空
     * @return 更新后的单图记录
     */
    public StoredImageRender update(RenderStatus status, String receiptId, String supportId, long nextCheckAt,
                                    String message, Long missingSince) {
        return new StoredImageRender(status, idempotencyKey, model, prompt,
                receiptId == null ? this.receiptId : receiptId, this.supportId == null ? supportId : this.supportId,
                nextCheckAt, message, layout, missingSince);
    }

    /**
     * 记录已经完整落盘的原图布局，保留其他状态信息。
     *
     * @param layout 已通过像素和证据校验的布局
     * @return 指向新成图的单图记录
     */
    public StoredImageRender publishedLayout(ImageLayout layout) {
        return new StoredImageRender(RenderStatus.COMPLETE, idempotencyKey, model, prompt, receiptId, supportId, 0, null, layout, null);
    }
}
