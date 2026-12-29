package vn.spenairmouse.dex

internal enum class PenButtonAction(val key: String) {
    LEFT_CLICK("left_click"),
    DOUBLE_CLICK("double_click"),
    RIGHT_CLICK("right_click"),
    MIDDLE_CLICK("middle_click"),
    TOGGLE_SCROLL("toggle_scroll"),
    BACK("back"),
    FORWARD("forward"),
    NONE("none");

    companion object {
        private val byKey = entries.associateBy { it.key }

        fun fromKeyOrNull(key: String?): PenButtonAction? = key?.let { byKey[it] }

        fun fromKey(key: String?, fallback: PenButtonAction): PenButtonAction =
            fromKeyOrNull(key) ?: fallback
    }
}

internal enum class PenButtonTrigger(
    val prefKey: String,
    val defaultAction: PenButtonAction,
) {
    SINGLE_CLICK("btnSingleClick", PenButtonAction.LEFT_CLICK),
    DOUBLE_CLICK("btnDoubleClick", PenButtonAction.DOUBLE_CLICK),
    TRIPLE_CLICK("btnTripleClick", PenButtonAction.TOGGLE_SCROLL),
    LONG_PRESS("btnLongPress", PenButtonAction.RIGHT_CLICK),
}

internal data class PenButtonBindings(
    val singleClick: PenButtonAction = PenButtonTrigger.SINGLE_CLICK.defaultAction,
    val doubleClick: PenButtonAction = PenButtonTrigger.DOUBLE_CLICK.defaultAction,
    val tripleClick: PenButtonAction = PenButtonTrigger.TRIPLE_CLICK.defaultAction,
    val longPress: PenButtonAction = PenButtonTrigger.LONG_PRESS.defaultAction,
) {
    fun actionFor(trigger: PenButtonTrigger): PenButtonAction = when (trigger) {
        PenButtonTrigger.SINGLE_CLICK -> singleClick
        PenButtonTrigger.DOUBLE_CLICK -> doubleClick
        PenButtonTrigger.TRIPLE_CLICK -> tripleClick
        PenButtonTrigger.LONG_PRESS -> longPress
    }

    fun withAction(trigger: PenButtonTrigger, action: PenButtonAction): PenButtonBindings = when (trigger) {
        PenButtonTrigger.SINGLE_CLICK -> copy(singleClick = action)
        PenButtonTrigger.DOUBLE_CLICK -> copy(doubleClick = action)
        PenButtonTrigger.TRIPLE_CLICK -> copy(tripleClick = action)
        PenButtonTrigger.LONG_PRESS -> copy(longPress = action)
    }

    fun isDefault(): Boolean = this == DEFAULT

    companion object {
        val DEFAULT = PenButtonBindings()
    }
}
