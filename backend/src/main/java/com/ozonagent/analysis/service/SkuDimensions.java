package com.ozonagent.analysis.service;

import com.ozonagent.analysis.model.FactEvidence;
import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 核对规格名中的尺寸选项与页面本体尺寸字段，保留数字和单位的来源。 */
final class SkuDimensions {
    private static final String NUMBER = "[0-9]+(?:[.,][0-9]+)?";
    private static final String UNIT = "毫米|厘米|公分|米|mm|cm|m";
    private static final String AXIS = "(" + NUMBER + ")\\h*(" + UNIT + ")?";
    private static final String MULTIPLICATION = "\\h*[×x*✕]\\h*";
    private static final Pattern AXES = Pattern.compile("(?iu)(?<![a-z\\d.])" + AXIS + MULTIPLICATION + AXIS
            + "(?:" + MULTIPLICATION + AXIS + ")?(?![a-z\\d件套层包片枚个针号孔]|" + MULTIPLICATION + "\\d)");
    private static final Pattern LABELLED_AXIS = Pattern.compile("(?iu)(高度|杯高|口径|直径|长度|全长|宽度|厚度|长|宽|高|厚)"
            + "\\h*[:：]?\\h*(" + NUMBER + ")\\h*(" + UNIT + ")(?![a-z])");
    private static final Pattern ANY_LENGTH = Pattern.compile("(?iu)(?<![a-z0-9.,+−-])(" + NUMBER + ")\\h*(" + UNIT + ")(?![a-z0-9])");
    private static final Pattern DIMENSION_FIELD = Pattern.compile("(?imu)^\\h*(?:(?:商品|产品|本体)\\h*)?尺寸"
            + "(?:\\h*[(（](" + UNIT + ")[)）])?\\h*[:：]\\h*([^\\r\\n]+)");
    private static final Pattern PACKAGING = Pattern.compile("包装|外箱|外盒|彩盒|纸箱|盒尺寸|袋尺寸|盒装|袋装|package", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXTERNAL_MEASUREMENT = Pattern.compile("适配|适用|兼容|接口|配套|以内|以上|以下|\\bfor\\b",
            Pattern.CASE_INSENSITIVE);

    /**
     * 从选定 SKU 读本体规格。裸规格的单位仅在同一尺寸字段有明确一致标记且可匹配选项时补齐。
     *
     * @param skuName 已解码的当前规格名称
     * @param description 采集原文的页面属性
     * @param skuId 当前选定规格
     * @param skuEvidence 保留采集原文的规格名称证据
     * @return 已确认尺寸、带线索的缺口或冲突记录
     */
    static ProductFact extract(String skuName, String description, String skuId, FactEvidence skuEvidence) {
        String normalizedSku = Normalizer.normalize(skuName, Normalizer.Form.NFKC);
        // 加号后的附件与包装规格不能替代本体尺寸。
        String sizeContext = bodyName(normalizedSku);
        List<Measurement> sizes = tuples(sizeContext);
        boolean packaging = PACKAGING.matcher(sizeContext).find();
        if (sizes.size() == 1 && !packaging) {
            return resolveTuple(sizes.getFirst(), description, skuId, skuEvidence);
        }
        Matcher single = LABELLED_AXIS.matcher(sizeContext);
        if (sizes.isEmpty() && !packaging && single.find()) {
            String axis = single.group(1);
            String value = positiveNumber(single.group(2));
            String unit = metricUnit(single.group(3));
            if (value != null && !single.find()) {
                return fact(skuId, "本体" + axis, value, unit, FactStatus.CONFIRMED, List.of(skuEvidence), null);
            }
        }
        if (sizes.isEmpty() && !packaging) {
            Measurement nominalLength = nominalLength(sizeContext);
            if (nominalLength != null) {
                return fact(skuId, "本体规格长度", nominalLength.value(), nominalLength.unit(), FactStatus.CONFIRMED,
                        List.of(skuEvidence), null);
            }
        }
        boolean hasClue = !sizes.isEmpty() || ANY_LENGTH.matcher(normalizedSku).find();
        String reason = hasClue ? "规格名称包含尺寸线索，需确认测量对象及单位。" : "需核实选定 SKU 对应的商品本体尺寸。";
        return fact(skuId, "本体尺寸", null, null, FactStatus.MISSING, hasClue ? List.of(skuEvidence) : List.of(), reason);
    }

    /**
     * 读取本体规格名中唯一带长度单位的数值。选项本身可以作为标称依据，量取端点仍须由原图提供。
     *
     * @param selected 选定规格名中本体部分的规范化文字
     * @return 可归属于选定规格的长度，名称有歧义时返回空
     */
    private static Measurement nominalLength(String selected) {
        Matcher size = ANY_LENGTH.matcher(selected);
        if (!size.find() || EXTERNAL_MEASUREMENT.matcher(selected).find()) {
            return null;
        }
        String value = positiveNumber(size.group(1));
        String unit = metricUnit(size.group(2));
        if (value == null || size.find()) {
            return null;
        }
        String namePattern = size.replaceFirst("#").replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        if (namePattern.codePoints().noneMatch(Character::isLetter)) {
            return null;
        }
        return new Measurement(value, unit, false);
    }

    /**
     * 提取规格名中本体部分，组合项单独处理。
     *
     * @param name 已规范化的规格名
     * @return 加号前的规格文字
     */
    private static String bodyName(String name) {
        return name.split("\\+", 2)[0];
    }

    /**
     * 核对组合尺寸的单位。页面只使用同一个本体尺寸字段中的选项与单位。
     *
     * @param selected 规格名中明确选定的轴长组合
     * @param description 采集原文的页面属性
     * @param skuId 当前选定规格
     * @param skuEvidence 规格原文证据
     * @return 可用于尺寸图的事实或需核实的单位冲突
     */
    private static ProductFact resolveTuple(Measurement selected, String description, String skuId, FactEvidence skuEvidence) {
        if (selected.incompleteMixedUnits()) {
            return fact(skuId, "本体尺寸", selected.value(), null, FactStatus.CONFLICTING, List.of(skuEvidence),
                    "规格混用了多个长度单位，且部分轴没有单位。请核对测量值。");
        }
        List<FactEvidence> evidence = new ArrayList<>(List.of(skuEvidence));
        Set<String> units = new LinkedHashSet<>();
        if (selected.unit() != null) {
            units.add(selected.unit());
        }
        Matcher field = DIMENSION_FIELD.matcher(description);
        while (field.find()) {
            if (PACKAGING.matcher(field.group(2)).find()) {
                continue;
            }
            // 保留中文逗号的选项分隔含义，避免全角转换后被当作小数点。
            String normalizedValue = Normalizer.normalize(field.group(2).replace('，', '、'), Normalizer.Form.NFKC);
            List<Measurement> options = tuples(normalizedValue);
            Set<String> fieldUnits = new LinkedHashSet<>();
            Set<String> matchingUnits = new LinkedHashSet<>();
            boolean matched = false;
            addUnit(fieldUnits, metricUnit(field.group(1)));
            for (Measurement option : options) {
                addUnit(fieldUnits, option.unit());
                if (option.value().equals(selected.value())) {
                    matched = true;
                    addUnit(matchingUnits, option.unit());
                }
            }
            if (matched) {
                Set<String> supported = matchingUnits;
                if (matchingUnits.isEmpty() && selected.unit() == null) {
                    supported = fieldUnits;
                }
                if (!supported.isEmpty()) {
                    units.addAll(supported);
                    evidence.add(new FactEvidence("description", field.group().strip(), null));
                }
            }
        }
        if (units.size() == 1) {
            return fact(skuId, "本体尺寸", selected.value(), units.iterator().next(), FactStatus.CONFIRMED,
                    List.copyOf(evidence), null);
        }
        FactStatus status = units.isEmpty() ? FactStatus.MISSING : FactStatus.CONFLICTING;
        String reason = units.isEmpty() ? "已找到该规格的尺寸数值，页面缺少可核实的统一单位。" : "页面尺寸选项使用了不同的单位，需核实该规格。";
        return fact(skuId, "本体尺寸", selected.value(), null, status, List.copyOf(evidence), reason);
    }

    /**
     * 解析由乘号连接的两轴或三轴尺寸，保留原单位是否缺失。
     *
     * @param text 已规范化的规格名或尺寸字段
     * @return 按出现顺序排列的结构化测量值
     */
    private static List<Measurement> tuples(String text) {
        List<Measurement> sizes = new ArrayList<>();
        Matcher matcher = AXES.matcher(text);
        while (matcher.find()) {
            List<Measurement> axes = new ArrayList<>();
            int count = matcher.group(5) == null ? 4 : 6;
            for (int index = 1; index <= count; index += 2) {
                String number = positiveNumber(matcher.group(index));
                if (number != null) {
                    axes.add(new Measurement(number, metricUnit(matcher.group(index + 1)), false));
                }
            }
            if (axes.size() == count / 2) {
                Measurement size = combineAxes(axes);
                if (!sizes.contains(size)) {
                    sizes.add(size);
                }
            }
        }
        return sizes;
    }

    /**
     * 整组可以共用一个单位。若各轴均有单位，则可把米、厘米或毫米精确换算到同一单位。
     *
     * @param axes 按原文出现顺序的各轴长度与单位
     * @return 同一单位下的尺寸组合，混用且缺失单位时保留线索
     */
    private static Measurement combineAxes(List<Measurement> axes) {
        Set<String> units = new LinkedHashSet<>();
        for (Measurement axis : axes) {
            addUnit(units, axis.unit());
        }
        if (units.size() > 1 && axes.stream().noneMatch(axis -> axis.unit() == null)) {
            String target = units.contains("mm") ? "mm" : "cm";
            List<String> converted = new ArrayList<>();
            for (Measurement axis : axes) {
                int shift = metricScale(axis.unit()) - metricScale(target);
                converted.add(new BigDecimal(axis.value()).scaleByPowerOfTen(shift).stripTrailingZeros().toPlainString());
            }
            return new Measurement(String.join("×", converted), target, false);
        }
        String unit = units.size() == 1 ? units.iterator().next() : null;
        return new Measurement(String.join("×", axes.stream().map(Measurement::value).toList()), unit, units.size() > 1);
    }

    /**
     * 返回相对毫米移动小数点的位数，用于同组各轴换算。
     *
     * @param unit 支持的标准长度单位
     * @return 米、厘米或毫米对应的十进制位数
     */
    private static int metricScale(String unit) {
        return switch (unit) {
            case "m" -> 3;
            case "cm" -> 1;
            default -> 0;
        };
    }

    /**
     * 把尺寸小数规范成可比较的正数文本。
     *
     * @param text 正则匹配的数字
     * @return 正数的标准文本，零返回空
     */
    private static String positiveNumber(String text) {
        BigDecimal value = new BigDecimal(text.replace(',', '.'));
        return value.signum() > 0 ? value.stripTrailingZeros().toPlainString() : null;
    }

    /**
     * 统一长度单位的拼写。
     *
     * @param unit 规格名或字段中实际声明的单位，可为空
     * @return mm、cm 或 m，未声明时为空
     */
    private static String metricUnit(String unit) {
        if (unit == null) {
            return null;
        }
        return switch (unit.toLowerCase(Locale.ROOT)) {
            case "毫米" -> "mm";
            case "厘米", "公分" -> "cm";
            case "米" -> "m";
            default -> unit.toLowerCase(Locale.ROOT);
        };
    }

    /**
     * 记录页面实际给出的单位，缺失时跳过。
     *
     * @param units 单位候选集合
     * @param unit 原文中找到的规范化单位
     */
    private static void addUnit(Set<String> units, String unit) {
        if (unit != null) {
            units.add(unit);
        }
    }

    /**
     * 以已有尺寸事实 ID 构造结果，供旧报告和套图规划共同识别。
     *
     * @param skuId 选定规格
     * @param attribute 测量对象或轴的名称
     * @param value 规范化尺寸值，未知时为空
     * @param unit 原文有据可查的单位，未知时为空
     * @param status 当前核对状态
     * @param evidence 规格名和实际用于核实单位的字段
     * @param reason 待核实或冲突时的提示
     * @return 当前规格的本体尺寸事实
     */
    private static ProductFact fact(String skuId, String attribute, String value, String unit, FactStatus status,
                                    List<FactEvidence> evidence, String reason) {
        return new ProductFact("product-dimensions", attribute, value, unit, skuId, "商品本体", status, evidence, reason);
    }

    /** 规格或页面尺寸字段中的一项数值及其显式单位。 */
    private record Measurement(
            String value, // 用乘号分隔的规范化尺寸
            String unit, // 原文声明的长度单位，缺失时为空
            boolean incompleteMixedUnits // 组内存在不同单位且至少有一轴没有明示单位
    ) {
    }
}
