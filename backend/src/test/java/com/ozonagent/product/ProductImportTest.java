package com.ozonagent.product;

import com.ozonagent.product.controller.ProductImportController;
import com.ozonagent.product.model.Product;
import com.ozonagent.product.model.Sku;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.storage.ImportStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProductImportTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ProductImportService service = new ProductImportService(mapper);

    /**
     * 验证真实样本的规格图逐项对应，并核对存档字节。
     *
     * @param runs JUnit 为本次测试创建的临时运行目录
     * @throws Exception 样本读取、接口调用或快照读取失败时抛出
     */
    @Test
    void importsActualExportAndPreservesEverySkuImage(@TempDir Path runs) throws Exception {
        byte[] source = Files.readAllBytes(Path.of("../samples/outputs/1032151443349-6048243073245/input/product.json"));
        ProductImportController controller = new ProductImportController(service, new ImportStore(runs.toString()));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        MockHttpServletResponse response = mvc.perform(post("/api/imports")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(source))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse();
        JsonNode result = mapper.readTree(response.getContentAsByteArray());
        JsonNode skus = result.get("product").get("skus");
        assertEquals(12, skus.size());
        JsonNode rawSkus = mapper.readTree(source).get("skuList");
        for (int index = 0; index < skus.size(); index++) {
            assertEquals(rawSkus.get(index).get("_skuId"), skus.get(index).get("skuId"));
            assertEquals(rawSkus.get(index).get("_skuImage"), skus.get(index).get("imageUrl"));
        }
        Path snapshot = runs.resolve("imports")
                .resolve(result.get("importId").asString())
                .resolve("source.json");
        assertArrayEquals(source, Files.readAllBytes(snapshot));
    }

    /**
     * 验证导入入口只接收有界的商品 JSON，已移除的上传格式和无效数据均不会落盘。
     *
     * @param runs 临时快照根目录
     * @throws Exception 模拟请求无法执行
     */
    @Test
    void rejectsFileUploadsAndInvalidSnapshots(@TempDir Path runs) throws Exception {
        ProductImportController controller = new ProductImportController(service, new ImportStore(runs.toString()));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(post("/api/imports").contentType(MediaType.MULTIPART_FORM_DATA))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(post("/api/imports").contentType(MediaType.TEXT_PLAIN).content("{}"))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(post("/api/imports").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/imports").contentType(MediaType.APPLICATION_JSON).content(new byte[1024 * 1024 + 1]))
                .andExpect(status().is(413));
        assertFalse(Files.exists(runs.resolve("imports")));
    }

    /** 验证缺少图片及平台 SKU ID 时仍可选款。 */
    @Test
    void allowsMissingImageAndFallsBackToSpecId() {
        Product product = service.parse(exportWith("{\"specId\":\"spec1\",\"name\":\"花环款\"}"));
        assertEquals("spec1", product.skus().getFirst().skuId());
        assertNull(product.skus().getFirst().imageUrl());
    }

    /** 验证损坏的文件和重复标识会终止导入。 */
    @Test
    void rejectsMalformedInputAndAmbiguousIds() {
        String sku = "{\"_skuId\":\"123\",\"name\":\"花环款\"}";
        assertThrows(IllegalArgumentException.class, () -> service.parse(exportWith(sku + "," + sku)));
        assertThrows(IllegalArgumentException.class, () -> service.parse(new byte[]{'{'}));
    }

    /** 用路亚钳样本的实际图片路径验证大图与缩略图指向同一素材。 */
    @Test
    void resolvesOriginalWithoutChangingOtherLinks() {
        String path = "/img/ibank/O1CN01VMMQvn1NU1fxb3qbu_!!2219472631572-0-cib.jpg";
        String cdn = "https://cbu01.alicdn.com";
        String query = "?key=a%2Fb#preview";
        String thumbnail = cdn + path + "_sum.jpg" + query;
        Sku sku = parseSkuImage(thumbnail);
        assertEquals(cdn + path + query, sku.imageUrl());
        assertEquals(thumbnail, sku.thumbnailUrl());

        String otherHost = "https://example.org" + path + "_sum.jpg";
        assertEquals(otherHost, parseSkuImage(otherHost).imageUrl());
        assertNull(parseSkuImage(cdn + path).thumbnailUrl());
    }

    /**
     * 用指定规格图地址导入单个 SKU。
     *
     * @param url 采集器写入的图片地址
     * @return 工作台使用的规格摘要
     */
    private Sku parseSkuImage(String url) {
        String row = """
                {"_skuId":"6261284899481","name":"路亚钳","_skuImage":"%s"}
                """.formatted(url);
        return service.parse(exportWith(row)).skus().getFirst();
    }

    /**
     * 使用指定规格记录构造最小商品快照。
     *
     * @param rows 插入 skuList 数组的 JSON 记录，以逗号分隔
     * @return 可直接交给导入服务解析的 UTF-8 商品快照
     */
    private byte[] exportWith(String rows) {
        return ("{\"productName\":\"杯子\",\"offerId\":\"1\",\"skuList\":[" + rows + "]}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
