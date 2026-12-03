package com.ozonagent.generation.model;

/** 一张计划图从准备到落盘的状态。 */
public enum RenderStatus {
    NOT_STARTED,
    WAITING,
    UNCONFIRMED,
    BASE_READY,
    COMPLETE,
    FAILED,
    NEEDS_REVIEW;

    /**
     * 判断供应商是否可能仍在执行本次请求，包括已暂停查询的操作。
     *
     * @return 尚未取得确定结果，另行提交可能重复计费时为 true
     */
    public boolean awaitsProviderResult() {
        return this == WAITING || this == UNCONFIRMED;
    }
}
