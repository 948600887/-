package com.example.stockdiary.data.dividend

/**
 * 估算口径的统一措辞：分红记录只存「每十份派息」，没有存派息当天的持仓数量，
 * 所以凡是用**当前持仓**回算出来的分红金额（今年已收/预计、年度预计、月均、收息日历、
 * 分红通知、导出合计）都是估算值，界面/通知/导出必须在汇总区或标题行讲清楚。
 *
 * 统一成这一份常量，避免各页面各写一套说法（「按当前份额估算」「估算值」……）。
 * 克制原则：只在汇总区或标题行标**一次**，不在每行数字旁重复堆标注。
 */
const val ESTIMATED_BY_CURRENT_HOLDINGS = "按当前持仓估算"

/** 标题后括注估算口径，例如「今年收息进度（按当前持仓估算）」。 */
fun titleWithEstimateDisclosure(title: String): String =
    "$title（$ESTIMATED_BY_CURRENT_HOLDINGS）"

/** 卡片底部/说明行里的一句估算口径说明。 */
fun estimateDisclosureNote(subject: String): String = "$subject$ESTIMATED_BY_CURRENT_HOLDINGS"
