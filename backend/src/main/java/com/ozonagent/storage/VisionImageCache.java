package com.ozonagent.storage;

import com.ozonagent.analysis.model.ImageObservation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/** 保存每张图片的观察，供不同 SKU 和不同导入复用。 */
@Component
public class VisionImageCache {
    private final Path directory;
    private final ObjectMapper mapper;

    /**
     * 在运行目录中建立按图片内容索引的观察缓存。
     *
     * @param runsDir 运行数据根目录
     * @param mapper 缓存内容的 JSON 读写器
     */
    public VisionImageCache(@Value("${ozon.runs-dir:runs}") String runsDir, ObjectMapper mapper) {
        this.directory = Path.of(runsDir).resolve("analysis-cache").resolve("images");
        this.mapper = mapper;
    }

    /**
     * 按输入摘要读取单张图片。模型明确返回的空观察列表也是有效结果。
     *
     * @param key 由图片内容、媒体类型和模型配置生成的 SHA-256 摘要
     * @return 已保存的观察，缓存未命中时返回 null
     * @throws IOException 读取缓存失败
     */
    public List<ImageObservation> read(String key) throws IOException {
        Path file = directory.resolve(key + ".json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        ImageObservation[] observations = mapper.readValue(file.toFile(), ImageObservation[].class);
        return List.of(observations);
    }

    /**
     * 原子落盘单张图片的观察，之后可以独立复用。
     *
     * @param key 由该图片和模型配置生成的摘要
     * @param observations 按图片位置校验过的观察
     * @throws IOException 写入缓存或发布失败
     */
    public void save(String key, List<ImageObservation> observations) throws IOException {
        Files.createDirectories(directory);
        Path target = directory.resolve(key + ".json");
        Path staging = Files.createTempFile(directory, "vision-", ".tmp");
        try {
            mapper.writeValue(staging.toFile(), observations);
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging);
        }
    }
}
