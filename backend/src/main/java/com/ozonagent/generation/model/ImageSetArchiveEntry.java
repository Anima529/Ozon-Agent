package com.ozonagent.generation.model;

import java.nio.file.Path;

/** 已确定版本的一张成图及其 ZIP 条目名。 */
public record ImageSetArchiveEntry(
        String name, // 由服务端根据计划顺序生成的 ZIP 内文件名
        Path image // 已校验可下载的本地 PNG 文件
) {
}
