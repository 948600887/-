package com.example.stockdiary.utils

/**
 * 名称匹配用的**繁→简归一**：只做常见繁体字的查表替换，不做任何语义/模糊转换。
 *
 * 为什么要它（2027-01-02 真机）：用户资产名可能来自券商/一码通导入或手工录入，混用繁体
 * —— `国投白銀LOF`、`嘉实黃金LOF`。穿透分类的关键词匹配（白银 / 黄金 / 转债 / 货币）
 * 是简体字面量，繁体一律不命中：161226（真实类型=商品）因此掉到「纯债基金」，
 * 160719（QDII-商品）掉到「无法判断」。
 *
 * 约束：
 * - 只处理**关键词里会出现**的繁体字及其邻近字，未收录的字原样保留；
 * - 纯函数、无副作用，可在 JVM 单测里直接验证；
 * - 只用于**匹配**，不用于展示或落库（展示仍用用户原始名称）。
 */
object NameMatchText {

    private val TRADITIONAL_TO_SIMPLIFIED: Map<Char, Char> = mapOf(
        // 穿透分类关键词（商品 / 债券 / 货币）
        '銀' to '银',
        '黃' to '黄',
        '債' to '债',
        '轉' to '转',
        '氣' to '气',
        '貨' to '货',
        '幣' to '币',
        '貴' to '贵',
        '屬' to '属',
        // 基金/资产名称里的常见繁体字（基金全称、简称、券商导入名）
        '證' to '证',
        '國' to '国',
        '東' to '东',
        '華' to '华',
        '實' to '实',
        '產' to '产',
        '業' to '业',
        '資' to '资',
        '聯' to '联',
        '盤' to '盘',
        '碼' to '码',
        '稱' to '称',
        '價' to '价',
        '淨' to '净',
        '億' to '亿',
        '豐' to '丰',
        '興' to '兴',
        '雙' to '双',
        '創' to '创',
        '穩' to '稳',
        '匯' to '汇',
        '區' to '区',
        '優' to '优',
        '寶' to '宝',
        '亞' to '亚',
        '環' to '环',
        '龍' to '龙',
        '電' to '电',
        '動' to '动',
        '陽' to '阳',
        '廣' to '广',
        '發' to '发',
        '財' to '财',
        '務' to '务',
        '團' to '团',
        '際' to '际',
        '長' to '长',
        '時' to '时',
        '間' to '间',
        '萬' to '万',
        '個' to '个',
        '開' to '开',
        '關' to '关',
        '進' to '进',
        '遠' to '远',
        '鋼' to '钢',
        '鐵' to '铁',
        '質' to '质',
        // 2027-01-02 补缺：港股/QDII 名称常见繁体字（恆生、騰訊、灣區、鳳凰、滙豐、
        // 業績、重慶、銅業、網絡）。盈→盈无简繁差异，不列。
        '恆' to '恒',
        '騰' to '腾',
        '灣' to '湾',
        '鳳' to '凤',
        '滙' to '汇',
        '績' to '绩',
        '慶' to '庆',
        '銅' to '铜',
        '網' to '网'
    )

    /**
     * 把 [input] 里已收录的繁体字替换为简体；其余字符原样返回。
     *
     * 幂等：对简体串调用返回原值（不改变长度以外的任何内容）。
     */
    fun simplify(input: String): String {
        if (input.isEmpty()) return input
        var changed = false
        for (c in input) {
            if (TRADITIONAL_TO_SIMPLIFIED.containsKey(c)) {
                changed = true
                break
            }
        }
        if (!changed) return input
        return buildString(input.length) {
            for (c in input) append(TRADITIONAL_TO_SIMPLIFIED[c] ?: c)
        }
    }
}
