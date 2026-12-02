package com.ozonagent.generation.model;

/** 一张计划图从准备到落盘的状态。 */
public enum RenderStatus {
    NOT_STARTED,
    WAITING,
    UNCONFIRMED,
    BASE_READY,
    COMPLETE,
    FAILED,
    NEEDS_REVIEW
}
