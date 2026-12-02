package com.ozonagent.generation.model;

/** NervGate 单次提交或查询的规范化结果。 */
public record ImageProviderReply(
        RenderStatus status, // 供应商返回等待、底图到达或失败状态
        byte[] image, // 可解码的原始底图字节，等待与失败时为空
        String receiptId, // 后续领取所需的原操作编号
        String supportId, // 客服排查用的响应头编号
        long retryAfterSeconds, // 查询间隔，来自供应商响应或默认值
        String message, // 已整理的状态说明
        LookupOutcome lookupOutcome // 查询未取得图片时的供应商结论，普通提交或终态为空
) {
    /**
     * 创建普通供应商结果，未出现查询找不到原操作的情况。
     *
     * @param status 供应商操作状态
     * @param image 供应商返回的图片字节，可以为空
     * @param receiptId 供应商领取号，可以为空
     * @param supportId 供应商排查编号，可以为空
     * @param retryAfterSeconds 下次查询间隔
     * @param message 可显示的状态说明
     */
    public ImageProviderReply(RenderStatus status, byte[] image, String receiptId, String supportId,
                              long retryAfterSeconds, String message) {
        this(status, image, receiptId, supportId, retryAfterSeconds, message, null);
    }

    /** 供应商正常处理、找不到原操作或未能确认的非终态查询结果。 */
    public enum LookupOutcome {
        PROCESSING,
        NOT_FOUND,
        UNAVAILABLE
    }
}
