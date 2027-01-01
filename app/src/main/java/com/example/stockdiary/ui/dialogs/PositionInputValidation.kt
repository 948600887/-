package com.example.stockdiary.ui.dialogs

import com.example.stockdiary.database.AssetType

/**
 * 「加减仓」表单的纯校验逻辑。
 *
 * 产品方向 B：App 只做资产拍照，加减仓只改份额，不再询问成交单价。
 * 纯 Kotlin，不碰 Compose，可直接 JVM 单测。
 */

/** 加仓 / 减仓。用枚举而非裸字符串，避免 "加仓" 拼错后静默落进 else 分支。 */
enum class PositionAction { ADD, REDUCE }

/** [amount] 数量字段；null 表示该字段没问题。 */
data class PositionInputErrors(
    val amount: FieldError? = null
) {
    val isValid: Boolean
        get() = amount == null

    /** 第一个出错的字段名，用于聚焦并滚入可视区；全部合法则为 null */
    val firstField: String?
        get() = if (amount != null) "amount" else null

    /** 汇总提示，如「请检查：数量」；全部合法则为 null */
    val summary: String?
        get() = amount?.let { "请检查：${it.label}" }
}

/** 数量字段在不同类型下的叫法，错误提示要跟界面上的标签保持一致。 */
internal fun quantityLabel(type: AssetType): String = when (type) {
    AssetType.STOCK -> "买卖数量"
    AssetType.FUND -> "买卖份额"
    else -> "数量"
}

/**
 * 校验加减仓输入。
 *
 * @param currentBalance 当前持仓数量，减仓时用于判断有没有减超
 * @param label 数量字段的叫法，见 [quantityLabel]
 * @param requireWholeQuantity 场内基金份额只能整数（由 [com.example.stockdiary.utils.requiresWholeQuantity]
 *   判定），填小数要拦下并给出明确提示；场外基金/股票不受影响
 */
fun validatePositionInput(
    action: PositionAction,
    amount: String,
    currentBalance: Double,
    label: String = "数量",
    requireWholeQuantity: Boolean = false
): PositionInputErrors {
    val quantity = amount.toDoubleOrNull()

    return PositionInputErrors(
        amount = when {
            // 刚打开时输入框是空的，先不报错，等用户动过或点了确认再说
            quantity == null -> FieldError(label, "请输入有效数字")
            quantity <= 0 -> FieldError(label, "必须大于 0")
            // 场内基金份额只能整数：小数份额无法在交易所成交，也避免加减仓后被显示成整数
            // 掩盖真实持仓。存量已是小数的记录不改写，只在编辑输入时拦截。
            requireWholeQuantity && quantity % 1.0 != 0.0 ->
                FieldError(label, "场内基金份额必须为整数")
            // 减仓减到等于持仓会把这条资产整条删掉（仓储层 quantity >= balance 即删除），
            // 那不是「减仓」，应该走「删除资产」。这里直接判为不合法。
            action == PositionAction.REDUCE && quantity > currentBalance ->
                FieldError(label, "减仓数量不能超过持仓 ${currentBalance.formatQuantity()}")
            action == PositionAction.REDUCE && quantity == currentBalance ->
                FieldError(label, "会清空该持仓（等于删除资产），若要清仓请用删除")
            else -> null
        }
    )
}

/** 持仓数量在提示里的写法：整数就不拖小数点，避免「减仓数量不能超过持仓 1000.0」。 */
private fun Double.formatQuantity(): String =
    if (this % 1.0 == 0.0) this.toLong().toString() else this.toString()
