package com.ozonagent.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** 按独立导入 ID 保存采集快照，供后续任务复用。 */
@Component
public class ImportStore {
    private final Path imports;

    /**
     * 定位运行目录中的导入快照目录。
     *
     * @param runsDir 应用配置的运行数据根目录
     */
    public ImportStore(@Value("${ozon.runs-dir:runs}") String runsDir) {
        imports = Path.of(runsDir).resolve("imports");
    }

    /**
     * 按新导入标识保存原始字节并返回该标识。
     *
     * @param source 链接采集器提交的原始 JSON 字节
     * @return 可用于定位已保存快照的导入 ID
     * @throws IOException 创建目录或写入文件失败时抛出
     */
    public UUID save(byte[] source) throws IOException {
        UUID id = UUID.randomUUID();
        Files.createDirectories(imports);
        Path directory = Files.createDirectory(imports.resolve(id.toString()));
        Files.write(directory.resolve("source.json"), source);
        return id;
    }

    /**
     * 根据导入标识定位该次导入的快照根目录，供原文和素材共用。
     *
     * @param importId 系统生成的导入标识
     * @return 对应快照及其素材的目录
     */
    public Path directory(UUID importId) {
        return imports.resolve(importId.toString());
    }
}
