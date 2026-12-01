package com.ozonagent.analysis.model;

/**
 * 单张商品图片上可定位的观察，与 SKU 和素材编号无关。
 *
 * @param attribute 属性名称
 * @param value 图中读出的值
 * @param unit 数值单位，观察项无单位时为空
 * @param subject 图中的部件、物品或测量对象
 * @param excerpt 图中可见文字或可见特征
 * @param position 证据在该图中的位置
 */
public record ImageObservation(
        String attribute,
        String value,
        String unit,
        String subject,
        String excerpt,
        String position
) {
}
