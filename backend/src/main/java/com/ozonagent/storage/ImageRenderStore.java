package com.ozonagent.storage;

import com.ozonagent.generation.model.ImageLayout;
import com.ozonagent.generation.model.ImageRevision;
import com.ozonagent.generation.model.StoredImageRender;
import com.ozonagent.planning.model.ProductImagePlan;
import com.ozonagent.product.service.SkuAssetService;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** 按导入、SKU 和计划版本保存单图状态及产物。 */
@Component
public class ImageRenderStore {
    private final ImportStore imports;
    private final SkuAssetService assets;
    private final ObjectMapper mapper;

    /**
     * 复用导入目录与 SKU 目录标识。
     *
     * @param imports 商品导入快照的存储
     * @param assets 提供稳定 SKU 目录标识的素材服务
     * @param mapper 计划及单图状态的序列化组件
     */
    public ImageRenderStore(ImportStore imports, SkuAssetService assets, ObjectMapper mapper) {
        this.imports = imports;
        this.assets = assets;
        this.mapper = mapper;
    }

    /**
     * 根据计划内容计算版本。变更文案、构图或证据后，新的计划拥有独立的生成记录。
     *
     * @param plan 已锁定的套图计划
     * @return 计划 SHA-256 摘要
     */
    public String version(ProductImagePlan plan) {
        return digest(mapper.writeValueAsBytes(plan));
    }

    /**
     * 定位当前布局对应的成图文件。新布局独立落盘，避免覆盖此前的成图。
     *
     * @param directory 单图产物目录
     * @param layout 原图布局，旧版和默认排版为空
     * @return 当前布局的完整 PNG 路径
     */
    public Path output(Path directory, ImageLayout layout) {
        if (layout == null) {
            return directory.resolve("output.png");
        }
        return directory.resolve("layout-" + digest(mapper.writeValueAsBytes(layout)) + ".png");
    }

    /**
     * 计算用于存储定位的稳定内容摘要。
     *
     * @param bytes 已序列化的 JSON 内容
     * @return 小写十六进制的 SHA-256 摘要
     */
    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * 定位某张计划图的状态和产物目录。
     *
     * @param importId 商品导入 ID
     * @param skuId 选定规格 ID
     * @param version 服务端计算的计划摘要
     * @param imageId 服务端生成的计划图片 ID
     * @return 当前图的本地目录
     */
    public Path directory(UUID importId, String skuId, String version, String imageId) {
        Path skuKey = assets.assetDirectory(importId, skuId).getFileName();
        return imports.directory(importId).resolve("generation").resolve(skuKey).resolve(version).resolve(imageId);
    }

    /**
     * 为每次单图重生成分配独立目录，保留先前成功或失败的请求和产物。
     *
     * @param directory 当前计划的单图目录
     * @param revisionId 已校验的单图新版操作 ID
     * @return 本次重生成的状态和文件目录
     */
    public Path revisionDirectory(Path directory, UUID revisionId) {
        return directory.resolve("revisions").resolve(revisionId.toString());
    }

    /**
     * 读取当前重生成版本。升级之前的记录继续按原目录读取。
     *
     * @param directory 当前计划的单图目录
     * @return 已选用的重生成版本，尚未重生成时为空
     * @throws IOException 版本索引无法读取
     */
    public ImageRevision activeRevision(Path directory) throws IOException {
        Path index = directory.resolve("active-revision.json");
        return Files.isRegularFile(index) ? mapper.readValue(index.toFile(), ImageRevision.class) : null;
    }

    /**
     * 供应商调用前原子切换到已写入状态的新版本，刷新页面后可以恢复原操作。
     *
     * @param directory 当前计划的单图目录
     * @param revision 新版本及其上一张可用成图
     * @throws IOException 无法发布版本索引
     */
    public void selectRevision(Path directory, ImageRevision revision) throws IOException {
        write(directory.resolve("active-revision.json"), mapper.writeValueAsBytes(revision));
    }

    /**
     * 读取原操作记录，缺少文件表示尚未启动。
     *
     * @param directory 该张图的产物目录
     * @return 已保存的状态，没有记录时为空
     * @throws IOException 已保存状态无法读取
     */
    public StoredImageRender read(Path directory) throws IOException {
        Path state = directory.resolve("state.json");
        return Files.isRegularFile(state) ? mapper.readValue(state.toFile(), StoredImageRender.class) : null;
    }

    /**
     * 保存单图操作状态，供重启恢复和并发查询。
     *
     * @param directory 当前操作目录
     * @param state 操作状态及原凭证编号
     * @throws IOException 文件写入失败
     */
    public void save(Path directory, StoredImageRender state) throws IOException {
        write(directory.resolve("state.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(state));
    }

    /**
     * 保存该版本生成时的完整计划及证据快照。
     *
     * @param directory 当前单图目录
     * @param plan 套图生成的输入快照
     * @throws IOException 无法保存计划
     */
    public void snapshot(Path directory, ProductImagePlan plan) throws IOException {
        Path skuDirectory = directory.getParent().getParent();
        Path target = skuDirectory.resolve(version(plan)).resolve("plan.json");
        if (!Files.isRegularFile(target)) {
            write(target, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(plan));
        }
    }

    /**
     * 将文件写完整后原子发布，避免并发读取到截断内容。
     *
     * @param file 发布的最终路径
     * @param bytes 已就绪的数据
     * @throws IOException 创建目录、写入或移动失败
     */
    public void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Path staging = Files.createTempFile(file.getParent(), "image-render-", ".tmp");
        try {
            Files.write(staging, bytes);
            Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging);
        }
    }
}
