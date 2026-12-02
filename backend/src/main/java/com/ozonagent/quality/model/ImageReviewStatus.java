package com.ozonagent.quality.model;

/** 成图质检结论，供应商故障单独记录为审核失败。 */
public enum ImageReviewStatus {
    CHECKING,
    PASSED,
    NEEDS_CHANGES,
    MANUAL_REVIEW,
    FAILED
}
