package com.skyphone.overlay.agent

/**
 * Blocks anything that could delete or change the user's files/data (and money movement) until the
 * user explicitly allows it. The model never gets a shell or file API at all, so the only way it could
 * touch data is by tapping a UI button such as "删除" — those taps are intercepted here.
 */
object SafetyGuard {
    enum class Risk(val reason: String) {
        NONE(""),
        DATA_CHANGE("可能删除或修改手机里的文件/数据"),
        MONEY("涉及付款、转账或红包"),
        SYSTEM("可能卸载应用、清除数据或重置系统"),
    }

    private val DATA_WORDS = listOf(
        "删除", "删掉", "移除", "清空", "清除", "清理", "粉碎", "永久", "覆盖", "替换", "重命名", "移动到", "移至",
        "剪切", "回收站", "格式化", "撤销更改", "丢弃", "放弃修改", "还原文件",
        "delete", "remove", "erase", "wipe", "clear", "rename", "move to", "overwrite", "replace", "discard", "trash", "format",
    )
    private val MONEY_WORDS = listOf(
        "支付", "付款", "转账", "确认付款", "立即付款", "提现", "红包", "充值", "购买", "下单", "免密",
        "pay", "transfer", "purchase", "checkout", "buy now",
    )
    private val SYSTEM_WORDS = listOf(
        "卸载", "恢复出厂", "重置", "清除数据", "清除存储", "清除缓存", "强行停止", "停用",
        "uninstall", "factory reset", "reset", "clear data", "clear storage", "force stop", "disable",
    )
    /** Generic confirm buttons: risky only when a dangerous dialog is on screen. */
    private val CONFIRM_WORDS = listOf("确定", "确认", "好", "是", "继续", "同意", "ok", "yes", "confirm", "continue", "done")

    fun classify(text: String): Risk {
        val t = text.lowercase()
        if (t.isBlank()) return Risk.NONE
        return when {
            SYSTEM_WORDS.any { t.contains(it) } -> Risk.SYSTEM
            MONEY_WORDS.any { t.contains(it) } -> Risk.MONEY
            DATA_WORDS.any { t.contains(it) } -> Risk.DATA_CHANGE
            else -> Risk.NONE
        }
    }

    /**
     * @param targetLabel text/description/resource-id of the element being tapped (may be empty).
     * @param screenText all visible text on the current screen (lowercase), used for confirm dialogs.
     */
    fun assessTap(targetLabel: String, screenText: String): Risk {
        val direct = classify(targetLabel)
        if (direct != Risk.NONE) return direct
        val label = targetLabel.trim().lowercase()
        val isConfirm = label.isNotEmpty() && label.length <= 6 && CONFIRM_WORDS.any { label == it || label.startsWith(it) }
        if (isConfirm) return classify(screenText)
        return Risk.NONE
    }
}
