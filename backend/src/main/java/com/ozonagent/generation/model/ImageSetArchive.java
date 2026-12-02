package com.ozonagent.generation.model;

import java.util.List;

/** 预检通过的套图导出快照，图片按指定路径逐个读取。 */
public record ImageSetArchive(
        String fileName, // HTTP 附件的下载文件名
        List<ImageSetArchiveEntry> images, // 按原套图计划顺序排列的成图
        byte[] planJson, // 导出时对应的套图计划和事实证据
        byte[] qualityJson // 成图版本、审核结论与未解决的问题
) {
}
