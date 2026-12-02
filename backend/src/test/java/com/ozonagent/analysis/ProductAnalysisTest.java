package com.ozonagent.analysis;

import com.ozonagent.analysis.controller.ProductAnalysisController;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductAnalysis;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.analysis.service.ProductAnalysisService;
import com.ozonagent.analysis.service.ProductVisionClient;
import com.ozonagent.analysis.service.ProductVisionBatches;
import com.ozonagent.analysis.service.SkuTextFacts;
import com.ozonagent.product.service.ProductImportService;
import com.ozonagent.product.service.SkuAssetService;
import com.ozonagent.product.service.SkuImageDownloader;
import com.ozonagent.product.service.SkuMaterialBundleService;
import com.ozonagent.reasoning.NervGateReasoningClient;
import com.ozonagent.storage.ImportStore;
import com.ozonagent.storage.VisionImageCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProductAnalysisTest {
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 同次导入的单钳和套装共享页面属性，只有当前规格原文可证实套装附带项。
     *
     * @param runs 本次测试的报告目录
     * @throws Exception 模拟 HTTP 请求或本地报告读取失败
     */
    @Test
    void isolatesAccessoriesAndPersistsEvidencePerSku(@TempDir Path runs) throws Exception {
        String source = """
                {
                  "offerId":"932761860829", "productName":"彩钛路亚钳",
                  "description":"材质: 420不锈钢\\n颜色: 单钳,蓝路亚钳+黑色扣失手绳",
                  "skuList":[
                    {"_skuId":"6261284899488", "name":"鹰嘴21cm彩钛蓝路亚钳"},
                    {"_skuId":"6261284899480", "specDesc":"鹰嘴21cm彩钛蓝路亚钳+黑色扣失手绳"}
                  ],
                  "detailImages":["https://cbu01.alicdn.com/img/ibank/shared.jpg"]
                }
                """;
        ImportStore store = new ImportStore(runs.toString());
        UUID importId = store.save(source.getBytes(StandardCharsets.UTF_8));
        ProductImportService parser = new ProductImportService(mapper);
        SkuAssetService assets = new SkuAssetService(store, parser, new SkuImageDownloader(), mapper);
        SkuMaterialBundleService bundles = new SkuMaterialBundleService(store, parser, assets, mapper);
        ProductVisionClient disabled = new ProductVisionClient(mapper, new NervGateReasoningClient("", "", "", 5));
        ProductVisionBatches vision = new ProductVisionBatches(
                disabled, new VisionImageCache(runs.toString(), mapper), mapper, 4, 2
        );
        ProductAnalysisService service = new ProductAnalysisService(
                store, parser, assets, bundles, new SkuTextFacts(), vision, mapper
        );
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProductAnalysisController(service)).build();
        String base = "/api/imports/" + importId + "/skus/";
        String singlePath = base + "6261284899488/analysis";
        String setPath = base + "6261284899480/analysis";
        mvc.perform(get(singlePath)).andExpect(status().isNotFound());
        mvc.perform(post(base + "missing/analysis")).andExpect(status().isNotFound());

        MockHttpServletResponse singleResponse = mvc.perform(post(singlePath))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse();
        ProductAnalysis single = mapper.readValue(singleResponse.getContentAsByteArray(), ProductAnalysis.class);
        assertNull(single.reasoningModel());
        assertEquals("skuList[0].name", single.facts().getFirst().evidence().getFirst().reference());
        assertTrue(single.facts().stream().noneMatch(fact -> "规格组合项".equals(fact.attribute())));
        ProductFact size = single.facts().stream()
                .filter(fact -> "product-dimensions".equals(fact.id()))
                .findFirst().orElseThrow();
        assertEquals(FactStatus.CONFIRMED, size.status());
        assertEquals("本体规格长度", size.attribute());
        assertEquals("21", size.value());
        assertEquals("cm", size.unit());
        assertEquals("skuList[0].name", size.evidence().getFirst().reference());

        mvc.perform(post(setPath)).andExpect(status().isOk());
        MockHttpServletResponse setResponse = mvc.perform(get(setPath))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse();
        ProductAnalysis kit = mapper.readValue(setResponse.getContentAsByteArray(), ProductAnalysis.class);
        ProductFact accessory = kit.facts().stream()
                .filter(fact -> "规格组合项".equals(fact.attribute()))
                .findFirst().orElseThrow();
        assertEquals("黑色扣失手绳", accessory.value());
        assertEquals(FactStatus.CONFIRMED, accessory.status());
        assertEquals("skuList[1].specDesc", accessory.evidence().getFirst().reference());
        ProductFact kitSize = kit.facts().stream()
                .filter(fact -> "product-dimensions".equals(fact.id()))
                .findFirst().orElseThrow();
        assertEquals(size.value(), kitSize.value());
        assertEquals("skuList[1].specDesc", kitSize.evidence().getFirst().reference());
    }

    /** 页面材质字段存在不同值时保留两个原文证据，尺寸字段缺少时留下待核实项。 */
    @Test
    void retainsConflictingMaterialSources() {
        String source = """
                {"skuList":[{"name":"钓鱼钳"}],"description":"材质: 420不锈钢\\n材质：碳钢"}
                """;
        ProductFact material = new SkuTextFacts().extract(mapper.readTree(source), 0, "single").get(1);
        assertEquals(FactStatus.CONFLICTING, material.status());
        assertNull(material.value());
        assertEquals(2, material.evidence().size());
    }
}
