package com.ozonagent.planning.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;
import com.ozonagent.analysis.service.ImageMeasurements;
import com.ozonagent.planning.model.ImagePlan;
import com.ozonagent.planning.model.OmittedImageType;
import com.ozonagent.planning.model.PlanCopy;
import com.ozonagent.planning.model.PlanDraft;
import com.ozonagent.planning.model.PlanSourceMode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 校验套图的结构、当前规格素材、文案引用与参数来源。 */
@Component
public class ProductPlanValidator {
    private static final String DIMENSION_FACT_ID = "product-dimensions";
    private static final Pattern RUSSIAN_LETTER = Pattern.compile("\\p{IsCyrillic}");
    private static final String MEASUREMENT_AXIS = "[0-9]+(?:[.,][0-9]+)?";
    private static final String AXIS_SEPARATOR = "\\h*[×xXхХ*✕]\\h*";
    private static final Pattern MEASUREMENT_VALUE = Pattern.compile(MEASUREMENT_AXIS + "(?:" + AXIS_SEPARATOR + MEASUREMENT_AXIS + "){0,2}");
    private static final Pattern CAPTION_MEASUREMENT = Pattern.compile(
            "(?iu)(?<![\\p{L}\\p{N}.,+-])(" + MEASUREMENT_AXIS + "(?:" + AXIS_SEPARATOR + MEASUREMENT_AXIS
                    + "){0,2})\\h*(毫米|厘米|公分|米|mm|cm|m|мм|см|м)(?![\\p{L}\\p{N}])");
    private static final Map<String, String> DIMENSION_UNITS = Map.of(
            "mm", "мм", "毫米", "мм", "мм", "мм", "cm", "см", "厘米", "см", "公分", "см", "см", "см",
            "m", "м", "米", "м", "м", "м");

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
            if (fact == null || (fact.status() != FactStatus.CONFIRMED && fact.status() != FactStatus.OBSERVED) || blank(fact.id())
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
     * 格式化文字规格或已归属当前款的原图标注，供需要尺寸文案的画面引用。
     *
     * @param fact 已通过商品事实筛选的一条记录
     * @param skuId 当前选定规格
     * @return 俄语尺寸标注，缺少当前款对应的数值及单位时为空
     */
    public String dimensionLabel(ProductFact fact, String skuId) {
        if (fact == null || !skuId.equals(fact.skuId()) || blank(fact.unit()) || blank(fact.value())
                || !MEASUREMENT_VALUE.matcher(fact.value()).matches()) {
            return null;
        }
        boolean text = fact.status() == FactStatus.CONFIRMED && DIMENSION_FACT_ID.equals(fact.id()) && "商品本体".equals(fact.subject());
        boolean image = fact.status() == FactStatus.OBSERVED && ImageMeasurements.hasExplicitLabel(fact);
        String unit = DIMENSION_UNITS.get(fact.unit().strip().toLowerCase(Locale.ROOT));
        if ((!text && !image) || unit == null) {
            return null;
        }
        return fact.value().replace('.', ',').replaceAll(AXIS_SEPARATOR, " × ") + " " + unit;
    }

    /**
     * 汇集可用尺寸及其规范写法。相同测量对象和属性存在不同图上读数时，保留观察供查看并排除其标注权限。
     *
     * @param usableFacts 当前 SKU 已核实且可定位的事实
     * @param skuId 当前选定规格
     * @return 按事实 ID 索引的俄语尺寸文案，缺少本体尺寸时为空
     */
    public Map<String, String> dimensionLabels(Map<String, ProductFact> usableFacts, String skuId) {
        Map<String, String> labels = new LinkedHashMap<>();
        Map<List<String>, Set<String>> readings = new LinkedHashMap<>();
        for (ProductFact fact : usableFacts.values()) {
            String label = dimensionLabel(fact, skuId);
            if (label == null) {
                continue;
            }
            labels.put(fact.id(), label);
            if (fact.status() == FactStatus.OBSERVED) {
                List<String> part = List.of(fact.subject().strip(), fact.attribute().strip());
                readings.computeIfAbsent(part, ignored -> new HashSet<>()).add(label);
            }
        }
        for (ProductFact fact : usableFacts.values()) {
            if (fact.status() == FactStatus.OBSERVED && labels.containsKey(fact.id())
                    && readings.get(List.of(fact.subject().strip(), fact.attribute().strip())).size() > 1) {
                labels.remove(fact.id());
            }
        }
        return labels;
    }

    /**
     * 校验每张图的数据和证据，保留模型的图型、排序和自由构图。
     *
     * @param draft 模型提交的结构化套图草稿
     * @param usableFacts 当前规格可供引用的事实索引
     * @param allowedMaterials 已确认适用于当前 SKU 的素材 ID
     * @param skuId 当前选定规格
     * @return 文案和引用经过检查的套图结构
     */
    public PlanDraft validate(PlanDraft draft, Map<String, ProductFact> usableFacts, Set<String> allowedMaterials, String skuId) {
        if (draft == null || draft.images() == null || draft.images().isEmpty()) {
            throw new IllegalArgumentException("images 至少要包含一张可执行的计划图");
        }
        Set<String> includedTypes = new HashSet<>();
        List<ImagePlan> checked = new ArrayList<>();
        Map<String, String> dimensionLabels = dimensionLabels(usableFacts, skuId);
        for (ImagePlan image : draft.images()) {
            if (image == null || blank(image.type())) {
                throw new IllegalArgumentException("图片类型缺失");
            }
            String type = image.type().strip();
            validateMaterial(image, allowedMaterials);
            List<PlanCopy> captions = validateCopy(image, usableFacts, skuId, dimensionLabels);
            boolean hasDimension = captions.stream().anyMatch(copy -> dimensionLabels.containsKey(copy.factId()));
            List<String> additionalGoals = PlanCoverage.additionalGoals(image, hasDimension);
            includedTypes.add(PlanCoverage.normalize(type));
            includedTypes.addAll(additionalGoals);
            String imageId = "image-" + (checked.size() + 1);
            checked.add(new ImagePlan(imageId, type, image.objective(), image.composition(),
                    PlanSourceMode.REFERENCE_GENERATION, image.materialId(), captions, null, additionalGoals));
        }

        List<OmittedImageType> omissions = new ArrayList<>();
        if (draft.omissions() != null) {
            for (OmittedImageType omission : draft.omissions()) {
                if (omission != null && !blank(omission.type()) && !blank(omission.reason())
                        && includedTypes.add(PlanCoverage.normalize(omission.type()))) {
                    omissions.add(omission);
                }
            }
        }
        return new PlanDraft(List.copyOf(checked), List.copyOf(omissions));
    }

    /**
     * 确认图像请求具有可执行的构图和当前规格的参考素材。
     *
     * @param image 当前单图草稿
     * @param allowedMaterials 已确认可用的本地素材 ID
     */
    private void validateMaterial(ImagePlan image, Set<String> allowedMaterials) {
        if (blank(image.objective()) || blank(image.composition())
                || blank(image.materialId()) || !allowedMaterials.contains(image.materialId())) {
            throw new IllegalArgumentException(image.type() + " 缺少构图信息或引用了当前规格不可用的图片");
        }
    }

    /**
     * 核对图片所用的来源和实际要写入画面的参数。空文案可仅为画面提供证据。
     *
     * @param image 当前单图草稿
     * @param usableFacts 当前 SKU 允许引用的已核实事实
     * @param skuId 当前选定规格
     * @param dimensionLabels 当前款无冲突的可用尺寸及其俄语写法
     * @return 可展示的俄语文案及对应事实 ID
     */
    private List<PlanCopy> validateCopy(ImagePlan image, Map<String, ProductFact> usableFacts, String skuId,
                                        Map<String, String> dimensionLabels) {
        List<PlanCopy> copyEntries = image.copy() == null ? List.of() : image.copy();
        List<PlanCopy> checked = new ArrayList<>();
        boolean dimensionImage = "DIMENSION".equals(PlanCoverage.normalize(image.type()));
        String selectedSize = dimensionLabels.get(DIMENSION_FACT_ID);
        boolean hasDimension = false;
        for (PlanCopy copy : copyEntries) {
            ProductFact fact = copy == null || blank(copy.factId()) ? null : usableFacts.get(copy.factId());
            if (fact == null) {
                throw new IllegalArgumentException(image.type() + " 的文案引用了未知、未确认或不适用当前 SKU 的事实");
            }
            String text = copy.text() == null ? "" : copy.text().strip();
            String label = dimensionLabels.get(fact.id());
            if (label != null) {
                checked.add(new PlanCopy(fact.id(), normalizeDimensionCopy(text, label, fact, skuId)));
                hasDimension = true;
                continue;
            }
            String slot = image.type() + " 第 " + (checked.size() + 1) + " 条文案";
            if (fact.status() == FactStatus.OBSERVED && ImageMeasurements.hasExplicitLabel(fact)) {
                throw new IllegalArgumentException(slot + "引用的图上尺寸存在冲突或缺少当前规格依据");
            }
            if (!text.isEmpty() && CaptionParameters.hasUnsupportedParameter(text, fact, skuId)) {
                Matcher measurement = CAPTION_MEASUREMENT.matcher(text);
                if (selectedSize != null && measurement.find()) {
                    // 任意图型里的纯尺寸标注均可归回当前规格中与数值、单位完全一致的事实。
                    if (measurement.start() == 0 && measurement.end() == text.length() && selectedSize.equals(formatMeasurement(measurement))) {
                        checked.add(new PlanCopy(DIMENSION_FACT_ID, selectedSize));
                        hasDimension = true;
                        continue;
                    }
                    throw new IllegalArgumentException(slot + " 含参数，须引用 " + DIMENSION_FACT_ID
                            + "（" + selectedSize + "），尺寸文案可留空由程序填写");
                }
                throw new IllegalArgumentException(slot + "不可自由填写参数或件数，引用 " + fact.id() + " 无法支持这些参数");
            }
            if (!text.isEmpty() && !RUSSIAN_LETTER.matcher(text).find()) {
                throw new IllegalArgumentException(slot + " 缺少俄语文字，若仅供画面参考可留空");
            }
            checked.add(new PlanCopy(fact.id(), text));
        }
        if (dimensionImage && !hasDimension) {
            throw new IllegalArgumentException("DIMENSION 须引用已核实的当前 SKU 本体尺寸");
        }
        return List.copyOf(checked);
    }

    /**
     * 核对数值和单位后规范尺寸写法，保留模型在标注周围安排的文字。
     *
     * @param text 模型写出的尺寸文案，可为空
     * @param label 已核实尺寸的规范俄语写法
     * @param fact 该文案引用的已核实本体尺寸事实
     * @param skuId 当前选定规格
     * @return 覆盖了规范尺寸值的文案
     */
    private String normalizeDimensionCopy(String text, String label, ProductFact fact, String skuId) {
        if (text.isEmpty()) {
            return label;
        }
        Matcher measurement = CAPTION_MEASUREMENT.matcher(text);
        if (!measurement.find() || !label.equals(formatMeasurement(measurement))) {
            throw new IllegalArgumentException("尺寸文案的数值或单位不符，证据为 " + label + "，也可将 text 留空");
        }
        String before = text.substring(0, measurement.start());
        String after = text.substring(measurement.end());
        if (CaptionParameters.hasUnsupportedParameter(before + " " + after, fact, skuId)) {
            throw new IllegalArgumentException("尺寸文案含其他无独立来源的参数，只可使用已核实的 " + label);
        }
        return before + label + after;
    }

    /**
     * 统一匹配到的乘号、小数分隔符和长度单位，保持原数值与单位含义。
     *
     * @param measurement 已定位到一处尺寸表达式的匹配结果
     * @return 用于比对同一规格事实的俄语尺寸文本
     */
    private String formatMeasurement(Matcher measurement) {
        String axes = measurement.group(1).replace('.', ',').replaceAll(AXIS_SEPARATOR, " × ");
        String unit = DIMENSION_UNITS.get(measurement.group(2).toLowerCase(Locale.ROOT));
        return axes + " " + unit;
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
