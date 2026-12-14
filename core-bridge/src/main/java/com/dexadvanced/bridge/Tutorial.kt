package com.dexadvanced.bridge

import android.content.Context
import androidx.annotation.IdRes
import androidx.annotation.StringRes
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned

data class TutorialGuide(val id: String, val version: Int, val steps: List<TutorialStep>)

data class TutorialStep(
    val id: String,
    @StringRes val title: Int,
    @StringRes val description: Int,
    val anchor: String? = null,
    @IdRes val nativeViewId: Int = 0,
    val applicable: (Context) -> Boolean = { true },
)

data class TutorialTargets(val active: String?, val update: (String, Rect?) -> Unit)
val LocalTutorialTargets = compositionLocalOf<TutorialTargets?> { null }

/** Add to the actual control or its container; never activate the control from the tutorial. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun Modifier.tutorialAnchor(id: String): Modifier = composed {
    val targets = LocalTutorialTargets.current ?: return@composed Modifier
    val requester = remember { BringIntoViewRequester() }
    DisposableEffect(id, targets.update) { onDispose { targets.update(id, null) } }
    LaunchedEffect(id, targets.active) {
        if (targets.active == id) requester.bringIntoView()
    }
    Modifier.bringIntoViewRequester(requester).onGloballyPositioned {
        targets.update(id, it.boundsInWindow().takeUnless(Rect::isEmpty))
    }
}
