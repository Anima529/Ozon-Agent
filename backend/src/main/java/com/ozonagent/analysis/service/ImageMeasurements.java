package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.ProductFact;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 核对图片观察中的尺寸是否由可定位的原图标注明示。 */
public final class ImageMeasurements {
    private static final String AXIS = "[0-9]+(?:[.,][0-9]+)?";
    private static final String AXES = AXIS + "(?:\\h*[×xX✕*]\\h*" + AXIS + "){0,2}";
    private static final Pattern AXIS_VALUES = Pattern.compile(AXES);
    private static final Pattern IMAGE_LABEL = Pattern.compile("(?iu)(?<![a-z0-9.,+−–~～-])(" + AXES
            + ")\\h*(毫米|厘米|公分|米|mm|cm|m)(?![a-z0-9])");
    private static final Pattern NON_BODY = Pattern.compile("包装|外箱|外盒|纸箱|纸盒|适配|兼容|赠品|随附|附带|附件|配件|估算|推算|按比例|目测");

    /** 避免实例化无状态的图片标注规则。 */
    private ImageMeasurements() {
    }

    /**
     * 核对模型读到的数值和单位是否确实出现在原图摘录中，并保留测量对象和位置约束。
     *
     * @param fact 单张图片上的一项观察，规格归属由调用侧另行核对
     * @return 图上有与观察匹配的长度标注时为 true
     */
    public static boolean hasExplicitLabel(ProductFact fact) {
        if (fact.subject() == null || fact.subject().isBlank() || fact.attribute() == null || fact.attribute().isBlank()
                || fact.evidence() == null || fact.evidence().size() != 1) {
            return false;
        }
        FactEvidence source = fact.evidence().getFirst();
        if (source == null || source.position() == null || source.position().isBlank() || source.excerpt() == null
                || NON_BODY.matcher(fact.subject() + " " + fact.attribute() + " " + source.excerpt()).find()) {
            return false;
        }
        String expected = metricLabel(fact.value(), fact.unit());
        if (expected == null) {
            return false;
        }
        Matcher mark = IMAGE_LABEL.matcher(Normalizer.normalize(source.excerpt(), Normalizer.Form.NFKC));
        // 原文写的是连在一起的多轴标注时，禁止从其中截取某一轴替代整组尺寸。
        return mark.find() && expected.equals(metricLabel(mark.group(1), mark.group(2))) && !mark.find();
    }

    /**
     * 用规范轴长和单位表示同一尺寸，便于比较图片读数与原文。
     *
     * @param value 一轴至三轴的原始数值
     * @param unit 原文中的长度单位
     * @return 可比较的数值和单位，格式无效时为空
     */
    private static String metricLabel(String value, String unit) {
        if (value == null || unit == null || !AXIS_VALUES.matcher(value).matches()) {
            return null;
        }
        String metricUnit = switch (unit.strip().toLowerCase(Locale.ROOT)) {
            case "毫米", "mm" -> "mm";
            case "厘米", "公分", "cm" -> "cm";
            case "米", "m" -> "m";
            default -> null;
        };
        if (metricUnit == null) {
            return null;
        }
        StringBuilder normalized = new StringBuilder();
        for (String axis : value.split("\\h*[×xX✕*]\\h*")) {
            BigDecimal number = new BigDecimal(axis.replace(',', '.'));
            if (number.signum() <= 0) {
                return null;
            }
            if (!normalized.isEmpty()) {
                normalized.append('×');
            }
            normalized.append(number.stripTrailingZeros().toPlainString());
        }
        return normalized + " " + metricUnit;
    }
}
