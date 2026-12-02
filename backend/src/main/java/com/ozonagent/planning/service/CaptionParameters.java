package com.ozonagent.planning.service;

import com.ozonagent.analysis.model.FactStatus;
import com.ozonagent.analysis.model.ProductFact;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 根据文案所引用的事实核对材质牌号和套装件数。 */
final class CaptionParameters {
    private static final Pattern PARAMETER = Pattern.compile(
            "(?iuU)\\p{N}|\\b(?:один|одна|одно|одну|одн(?:ого|ой|им|ом)|дв[ае]|двух|три|тр[её]х|"
                    + "четыре|четыр[её]х|пять|пяти|шесть|шести|семь|семи|восемь|восьми|девять|девяти|"
                    + "десять|десяти|дюжина|дюжины|пар[ауыой]|шт|штук[аи]?|"
                    + "мм|см|м|кг|мл|mm|cm|kg|ml|миллиметр\\p{L}*|сантиметр\\p{L}*|литр\\p{L}*|килограмм\\p{L}*|грамм\\p{L}*)\\b");
    private static final Pattern MATERIAL_CODE = Pattern.compile("(?i)[a-z]*[0-9]+[a-z0-9]*");
    private static final Pattern MATERIAL_GRADE = Pattern.compile(
            "(?iuU)\\b(?:стал[ьи]|сплав(?:а)?|марк[аиуе])\\h+([a-z]*[0-9]+[a-z0-9]*)(?![\\p{L}\\p{N}-])");
    private static final Set<String> BUNDLE_COUNT_ATTRIBUTES = Set.of("组合件数", "套装件数", "套装数量");
    private static final Pattern QUANTITY = Pattern.compile(
            "(?iuU)(?<![\\p{L}\\p{N}.,+-])([0-9]+)\\h*(?:штук[аи]?|шт\\.?)(?![\\p{L}\\p{N}])");

    /** 避免实例化无状态的文案规则。 */
    private CaptionParameters() {
    }

    /**
     * 检查尺寸之外的数量或参数，只放行引用事实明确支持的牌号和件数。
     *
     * @param text 待检查文案，或从文案中除去已核实尺寸后的部分
     * @param fact 该文案引用且已通过来源筛选的事实
     * @param skuId 当前选定规格
     * @return 仍有参数无法从该事实得到依据时为 true
     */
    static boolean hasUnsupportedParameter(String text, ProductFact fact, String skuId) {
        if (fact.status() != FactStatus.CONFIRMED) {
            return PARAMETER.matcher(text).find();
        }
        if ("product-material".equals(fact.id())) {
            return PARAMETER.matcher(withoutVerifiedGrade(text, fact.value())).find();
        }
        if (skuId.equals(fact.skuId()) && "套装".equals(fact.subject()) && "件".equals(fact.unit())
                && BUNDLE_COUNT_ATTRIBUTES.contains(fact.attribute())) {
            Matcher quantity = QUANTITY.matcher(text);
            if (quantity.find() && fact.value().equals(quantity.group(1))) {
                return PARAMETER.matcher(text.substring(0, quantity.start()) + " " + text.substring(quantity.end())).find();
            }
        }
        return PARAMETER.matcher(text).find();
    }

    /**
     * 暂时移走俄语材质上下文里与原文牌号完全相符的代码，供后续检查其他数字或单位。
     *
     * @param text 原始文案
     * @param sourceMaterial 结构化材质事实的原值
     * @return 掩去已验证牌号后的文案，仅供校验
     */
    private static String withoutVerifiedGrade(String text, String sourceMaterial) {
        Matcher grade = MATERIAL_GRADE.matcher(text);
        if (!grade.find()) {
            return text;
        }
        String code = grade.group(1).toUpperCase(Locale.ROOT);
        Matcher sourceCode = MATERIAL_CODE.matcher(sourceMaterial);
        while (sourceCode.find()) {
            if (code.equals(sourceCode.group().toUpperCase(Locale.ROOT))) {
                return text.substring(0, grade.start(1)) + " " + text.substring(grade.end(1));
            }
        }
        return text;
    }
}
