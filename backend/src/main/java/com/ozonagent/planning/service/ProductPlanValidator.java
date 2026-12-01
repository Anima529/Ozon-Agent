package com.ozonagent.planning.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.OmittedImageType;
import com.ozonagent.planning.model.PlanCopy;
import com.ozonagent.planning.model.PlanDraft;
import com.ozonagent.planning.model.PlanImageType;
import com.ozonagent.planning.model.PlanSourceMode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 确定规划可以使用的事实，并校验图型、素材和俄语文案的引用。 */
@Component
public class ProductPlanValidator {
    private static final Pattern RUSSIAN_LETTER = Pattern.compile("\\p{IsCyrillic}");
    private static final Pattern OTHER_LETTER = Pattern.compile("[\\p{L}&&[^\\p{IsCyrillic}]]");
    private static final String MEASUREMENT_AXIS = "[0-9]+(?:[.,][0-9]+)?";
    private static final Pattern MEASUREMENT_VALUE = Pattern.compile(MEASUREMENT_AXIS + "(?:\\s*×\\s*" + MEASUREMENT_AXIS + "){0,2}");
    // 数值由尺寸事实渲染。阻止自由文案中常见的尺寸单位与拼写出来的件数。
    private static final Pattern FREE_TEXT_PARAMETER = Pattern.compile(
            "(?iuU)\\p{N}|\\b(?:один|одна|одно|одну|одн(?:ого|ой|им|ом)|дв[ае]|двух|три|тр[её]х|"
                    + "четыр\\p{L}*|пят\\p{L}*|шест\\p{L}*|семь|семи|восемь|восьми|девят\\p{L}*|"
                    + "десят\\p{L}*|дюжин\\p{L}*|пар[ауыой]|штук\\p{L}*|"
                    + "мм|см|кг|мл|миллиметр\\p{L}*|сантиметр\\p{L}*|литр\\p{L}*|килограмм\\p{L}*)\\b");
    private static final Map<String, String> DIMENSION_UNITS = Map.of(
            "mm", "мм", "毫米", "мм", "cm", "см", "厘米", "см", "m", "м", "米", "м");
    private static final Set<String> DIRECT_USE = Set.of("功能", "用途", "规格用途", "适用用途", "使用方式", "使用动作",
            "操作动作", "固定方式", "摆放位置");
    private static final Set<String> DIRECT_SCENE = Set.of("规格用途", "适用场景", "适用用途", "使用场景", "实拍场景", "摆放位置");
    private static final Set<String> PRODUCT_CONTEXT = Set.of("product-category", "product-title", "sku-name");
    private static final Pattern DETAIL_ATTRIBUTE = Pattern.compile("(?:纹理|接缝|缝线|装饰|图案|表面结构|侧面结构|边缘结构|局部结构)$");

    /**
     * 从分析报告中挑出有证据的已确认事实。共用图必须明确归到当前 SKU 才能支持文案。
     *
     * @param candidates 商品理解报告的全部事实
     * @param skuId 当前规划的规格 ID
     * @param savedMaterialIds 当前素材包中实际可读取的图片 ID
     * @return 按报告顺序排列的可用事实，以事实 ID 建索引
     */
    public Map<String, ProductFact> eligibleFacts(
            List<ProductFact> candidates, String skuId, Set<String> savedMaterialIds
    ) {
        Map<String, ProductFact> usable = new LinkedHashMap<>();
        for (ProductFact fact : candidates) {
            if (fact == null || fact.status() != FactStatus.CONFIRMED || blank(fact.id())
                    || blank(fact.attribute()) || blank(fact.value()) || blank(fact.subject()) || fact.evidence() == null) {
                continue;
            }
            boolean scoped = skuId.equals(fact.skuId());
            if (!scoped && fact.skuId() != null) {
                continue;
            }
            if (!fact.evidence().isEmpty()
                    && fact.evidence().stream().allMatch(source -> supports(source, scoped, savedMaterialIds))) {
                usable.put(fact.id(), fact);
            }
        }
        return usable;
    }

    /**
     * 确认事实来源可定位。页面通用文字只接纳商品级描述，规格字段和图片须绑定 SKU。
     *
     * @param evidence 单条来源记录
     * @param scoped 事实是否已明确归属当前 SKU
     * @param savedMaterialIds 当前可访问的图片 ID
     * @return 该证据可用于当前计划时为 true
     */
    private boolean supports(FactEvidence evidence, boolean scoped, Set<String> savedMaterialIds) {
        if (evidence == null || blank(evidence.reference()) || blank(evidence.excerpt())) {
            return false;
        }
        if (!blank(evidence.position())) {
            return scoped && savedMaterialIds.contains(evidence.reference());
        }
        return scoped || "description".equals(evidence.reference()) || "productName".equals(evidence.reference());
    }

    /**
     * 找出可以标注在尺寸图上的本体测量值。规格名称和包装数值不参与。
     *
     * @param fact 已通过商品事实筛选的一条记录
     * @param skuId 当前选定规格
     * @return 俄语尺寸标注，缺少独立的本体测量证据时为空
     */
    public String dimensionLabel(ProductFact fact, String skuId) {
        if (!"product-dimensions".equals(fact.id()) || !skuId.equals(fact.skuId())
                || !"商品本体".equals(fact.subject()) || blank(fact.unit())
                || !MEASUREMENT_VALUE.matcher(fact.value()).matches()) {
            return null;
        }
        String unit = DIMENSION_UNITS.get(fact.unit());
        return unit == null ? null : fact.value().replace('.', ',').replaceAll("\\s*×\\s*", " × ") + " " + unit;
    }

    /**
     * 为需要具体证据的图型列出可引用的事实。规划和省略校验共用同一套规则。
     *
     * @param usableFacts 当前 SKU 已核实且可定位的事实
     * @param skuId 当前选定规格
     * @return 有明确依据的图型及其事实 ID
     */
    public Map<PlanImageType, List<String>> coverage(Map<String, ProductFact> usableFacts, String skuId) {
        Map<PlanImageType, List<String>> evidence = new EnumMap<>(PlanImageType.class);
        for (ProductFact fact : usableFacts.values()) {
            if (DETAIL_ATTRIBUTE.matcher(fact.attribute()).find()
                    && fact.evidence().stream().anyMatch(source -> !blank(source.position()))) {
                evidence.computeIfAbsent(PlanImageType.DETAIL, ignored -> new ArrayList<>()).add(fact.id());
            }
            if (DIRECT_USE.contains(fact.attribute())) {
                evidence.computeIfAbsent(PlanImageType.FUNCTION, ignored -> new ArrayList<>()).add(fact.id());
            }
            if (DIRECT_SCENE.contains(fact.attribute())) {
                evidence.computeIfAbsent(PlanImageType.SCENE, ignored -> new ArrayList<>()).add(fact.id());
            }
            if (dimensionLabel(fact, skuId) != null) {
                evidence.computeIfAbsent(PlanImageType.DIMENSION, ignored -> new ArrayList<>()).add(fact.id());
            }
        }
        return evidence;
    }

    /**
     * 校验图型分工、选定 SKU 素材和逐句证据，按已核实事实填充尺寸文案。
     *
     * @param draft 模型提交的结构化套图草稿
     * @param usableFacts 当前规格可供引用的事实索引
     * @param allowedMaterials 已确认适用于当前 SKU 的素材 ID
     * @param skuId 当前选定规格
     * @return 文案和引用经过检查的套图结构
     */
    public PlanDraft validate(PlanDraft draft, Map<String, ProductFact> usableFacts, Set<String> allowedMaterials, String skuId) {
        if (draft == null || draft.images() == null || draft.images().isEmpty() || draft.omissions() == null) {
            throw new IllegalArgumentException("必须返回 images 和 omissions，且 images 至少包含主图");
        }
        EnumSet<PlanImageType> accountedFor = EnumSet.noneOf(PlanImageType.class);
        Map<PlanImageType, List<String>> supportedTypes = coverage(usableFacts, skuId);
        List<ImagePlan> checked = new ArrayList<>();
        for (ImagePlan image : draft.images()) {
            if (image == null || image.type() == null) {
                throw new IllegalArgumentException("图片类型缺失");
            }
            boolean firstImage = checked.isEmpty();
            boolean mainImage = image.type() == PlanImageType.MAIN;
            if (mainImage != firstImage) {
                throw new IllegalArgumentException("套图须安排一张 MAIN 主图并放在第一张");
            }
            accountedFor.add(image.type());
            validateMaterial(image, allowedMaterials);
            List<PlanCopy> captions = validateCopy(image, usableFacts, supportedTypes.getOrDefault(image.type(), List.of()), skuId);
            String imageId = "image-" + (checked.size() + 1);
            checked.add(new ImagePlan(imageId, image.type(), image.objective(), image.composition(),
                    image.sourceMode(), image.materialId(), captions));
        }

        List<OmittedImageType> omissions = new ArrayList<>();
        for (OmittedImageType omission : draft.omissions()) {
            if (omission == null || omission.type() == null || blank(omission.reason()) || !accountedFor.add(omission.type())) {
                throw new IllegalArgumentException("省略项缺少图型或原因，或与其他图型重复");
            }
            if (supportedTypes.containsKey(omission.type())) {
                throw new IllegalArgumentException(omission.type() + " 已有可核实的依据，须为该图型安排明确的表达任务");
            }
            omissions.add(omission);
        }
        if (!accountedFor.equals(EnumSet.allOf(PlanImageType.class))) {
            throw new IllegalArgumentException("每种图型都需在 images 或 omissions 说明");
        }
        return new PlanDraft(List.copyOf(checked), List.copyOf(omissions));
    }

    /**
     * 校验构图内容与参考素材是否齐备，以及各图型要求的底图方式。
     *
     * @param image 当前单图草稿
     * @param allowedMaterials 已确认可用的本地素材 ID
     */
    private void validateMaterial(ImagePlan image, Set<String> allowedMaterials) {
        PlanImageType type = image.type();
        if (blank(image.objective()) || blank(image.composition()) || image.sourceMode() == null
                || blank(image.materialId()) || !allowedMaterials.contains(image.materialId())) {
            throw new IllegalArgumentException(type + " 缺少构图信息或引用了当前规格不可用的图片");
        }
        if (type == PlanImageType.MAIN && !"sku".equals(image.materialId())) {
            throw new IllegalArgumentException("MAIN 必须使用选定规格原图");
        }
        if ((type == PlanImageType.MAIN || type == PlanImageType.SCENE)
                && image.sourceMode() != PlanSourceMode.REFERENCE_GENERATION) {
            throw new IllegalArgumentException(type + " 须使用带参考图生成");
        }
        if ((type == PlanImageType.DETAIL || type == PlanImageType.DIMENSION)
                && image.sourceMode() != PlanSourceMode.ORIGINAL_LAYOUT) {
            throw new IllegalArgumentException(type + " 须使用原图排版");
        }
    }

    /**
     * 核对单图文案的来源。只允许从独立尺寸事实渲染尺寸数字。
     *
     * @param image 当前单图草稿
     * @param usableFacts 当前 SKU 允许引用的已核实事实
     * @param typeEvidence 直接支持该图型的事实 ID
     * @param skuId 当前选定规格
     * @return 可展示的俄语文案及对应事实 ID
     */
    private List<PlanCopy> validateCopy(ImagePlan image, Map<String, ProductFact> usableFacts,
                                        List<String> typeEvidence, String skuId) {
        if (image.copy() == null || image.copy().isEmpty() || image.copy().size() > 3) {
            throw new IllegalArgumentException(image.type() + " 须提供 1 至 3 条有事实引用的文案");
        }
        List<PlanCopy> checked = new ArrayList<>();
        boolean hasSpecificEvidence = false;
        for (PlanCopy copy : image.copy()) {
            ProductFact fact = copy == null ? null : usableFacts.get(copy.factId());
            if (fact == null) {
                throw new IllegalArgumentException(image.type() + " 的文案引用了未知、未确认或不适用当前 SKU 的事实");
            }
            if (image.type() == PlanImageType.DIMENSION) {
                String label = dimensionLabel(fact, skuId);
                if (label == null || !blank(copy.text())) {
                    throw new IllegalArgumentException("DIMENSION 须引用已核实的当前 SKU 本体尺寸，并留空 text");
                }
                checked.add(new PlanCopy(fact.id(), label));
                continue;
            }
            if (dimensionLabel(fact, skuId) != null || blank(copy.text())
                    || !RUSSIAN_LETTER.matcher(copy.text()).find() || OTHER_LETTER.matcher(copy.text()).find()
                    || FREE_TEXT_PARAMETER.matcher(copy.text()).find()) {
                throw new IllegalArgumentException(image.type() + " 须用简短俄语，文案不可自由填写参数或件数");
            }
            hasSpecificEvidence |= supportsImageType(image, fact, typeEvidence);
            checked.add(new PlanCopy(fact.id(), copy.text().strip()));
        }
        if ((image.type() == PlanImageType.FUNCTION || image.type() == PlanImageType.SCENE
                || image.type() == PlanImageType.DETAIL && !typeEvidence.isEmpty()) && !hasSpecificEvidence) {
            throw new IllegalArgumentException(image.type() + " 须引用支持其表达任务的事实和相应素材");
        }
        return List.copyOf(checked);
    }

    /**
     * 校验事实是否适合当前图型。有直接证据时优先采用，商品名只支持品类固有的普通用途。
     *
     * @param image 单图计划
     * @param fact 文案引用的已核实事实
     * @param typeEvidence 直接支持该图型的事实 ID
     * @return 当前事实可以支持图型表达时为 true
     */
    private boolean supportsImageType(ImagePlan image, ProductFact fact, List<String> typeEvidence) {
        if (typeEvidence.isEmpty()) {
            return PRODUCT_CONTEXT.contains(fact.id());
        }
        if (!typeEvidence.contains(fact.id())) {
            return false;
        }
        return image.type() != PlanImageType.DETAIL || fact.evidence().stream()
                .anyMatch(source -> image.materialId().equals(source.reference()) && !blank(source.position()));
    }

    /**
     * 判断必填文本是否缺失。
     *
     * @param value 待检查的名称、内容或证据片段
     * @return 空值或仅有空白时为 true
     */
    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
