package com.dexadvanced.lab

import android.content.Context
import android.graphics.Rect as ViewRect
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.dexadvanced.bridge.TutorialGuide
import com.dexadvanced.bridge.TutorialStep
import com.dexadvanced.bridge.tutorialAnchor
import kotlin.math.roundToInt

internal fun Modifier.tourAnchor(id: String) = tutorialAnchor(id)

internal data class TourPage(val page: String, val step: TutorialStep)

internal object TutorialProgress {
    private fun prefs(context: Context) = context.getSharedPreferences("tutorial_progress", Context.MODE_PRIVATE)

    fun remaining(context: Context, guide: TutorialGuide): List<TutorialStep> {
        val seen = prefs(context).getStringSet(guide.id, emptySet()).orEmpty()
        return guide.steps.filter { it.id !in seen && it.applicable(context) }
    }

    fun complete(context: Context, id: String, version: Int, steps: List<String>) {
        val prefs = prefs(context)
        val viewed = prefs.getStringSet(id, emptySet()).orEmpty() + steps
        prefs.edit().putStringSet(id, viewed).putInt("$id.version", version).apply()
    }
}

internal fun generalTour(installed: Boolean, pinned: String?): List<TourPage> = buildList {
    fun addStep(id: String, title: Int, body: Int, page: String, anchor: String?) {
        add(TourPage(page, TutorialStep(id, title, body, anchor)))
    }
    addStep("welcome", R.string.tour_welcome, R.string.tour_welcome_body, NavIds.OVERVIEW, "nav:overview")
    addStep("shizuku", R.string.shizuku_label, R.string.tour_shizuku_body, NavIds.OVERVIEW, "shizuku")
    addStep("modules", R.string.nav_modules, R.string.tour_modules_body, NavIds.MODULES, "search")
    if (installed) addStep("pin", R.string.tour_pin, R.string.tour_pin_body, NavIds.MODULES, "pin")
    if (pinned != null) addStep("reorder", R.string.tour_reorder, R.string.tour_reorder_body, NavIds.MODULES, "nav:$pinned")
    addStep("updates", R.string.tour_updates, R.string.tour_updates_body, NavIds.MODULES, "nav:modules")
    if (installed) addStep("remove", R.string.tour_remove, R.string.tour_remove_body, NavIds.MODULES, "remove")
    addStep("reports", R.string.bug_report_title, R.string.tour_reports_body, NavIds.SETTINGS, "bug-report")
    addStep("done", R.string.tour_done, R.string.tour_done_body, NavIds.OVERVIEW, null)
}

@Composable
internal fun nativeTutorialBounds(root: View, id: Int): Rect? {
    var bounds by remember(root, id) { mutableStateOf<Rect?>(null) }
    DisposableEffect(root, id) {
        var target: View? = null
        val listener = ViewTreeObserver.OnPreDrawListener {
            val view = root.findViewById<View>(id)
            if (view != null && view.isShown) {
                if (view !== target) {
                    target = view
                    view.requestRectangleOnScreen(ViewRect(0, 0, view.width, view.height), false)
                }
                val rect = ViewRect()
                val xy = IntArray(2)
                bounds = if (view.getLocalVisibleRect(rect)) {
                    view.getLocationInWindow(xy)
                    Rect((xy[0] + rect.left).toFloat(), (xy[1] + rect.top).toFloat(),
                        (xy[0] + rect.right).toFloat(), (xy[1] + rect.bottom).toFloat())
                } else null
            } else bounds = null
            true
        }
        val observer = root.viewTreeObserver
        observer.addOnPreDrawListener(listener)
        onDispose {
            if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            else root.viewTreeObserver.removeOnPreDrawListener(listener)
        }
    }
    return bounds
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GuidedTourOverlay(
    step: TutorialStep,
    anchorInWindow: Rect?,
    index: Int,
    count: Int,
    onBack: () -> Unit,
    onSkip: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler { if (index > 0) onBack() else onSkip() }
    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    val skipFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    val nextFocus = remember { FocusRequester() }
    val controls = buildList {
        add(skipFocus to onSkip)
        if (index > 0) add(backFocus to onBack)
        add(nextFocus to onNext)
    }
    var focused by remember { mutableStateOf(nextFocus) }
    var keyboardMode by remember { mutableStateOf(false) }
    LaunchedEffect(step.id) {
        focused = nextFocus
        nextFocus.requestFocus()
    }
    val hostWindow = LocalActivity.current?.window
    val handleKey by rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_TAB -> if (event.isShiftPressed) -1 else 1
            KeyEvent.KEYCODE_DPAD_LEFT -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT -> 1
            else -> 0
        }
        val activate = event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_SPACE
        val handled = direction != 0 || activate
        if (handled && event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
            keyboardMode = true
            val selected = controls.indexOfFirst { it.first == focused }.takeIf { it >= 0 } ?: controls.lastIndex
            if (activate) controls[selected].second()
            else {
                focused = controls[(selected + direction + controls.size) % controls.size].first
                focused.requestFocus()
            }
        }
        handled
    }
    DisposableEffect(hostWindow) {
        // A native panel or a recreated window may still own Android focus when the guide opens.
        val previous = hostWindow?.callback ?: return@DisposableEffect onDispose {}
        val callback = object : Window.Callback by previous {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean =
                handleKey(event) || previous.dispatchKeyEvent(event)
        }
        hostWindow.callback = callback
        onDispose { if (hostWindow.callback === callback) hostWindow.callback = previous }
    }
    fun focusBorder(target: FocusRequester) =
        if (keyboardMode && focused == target) BorderStroke(2.dp, colors.primary) else null
    var window by remember { mutableStateOf(Rect.Zero) }
    var cardHeight by remember { mutableStateOf(0) }
    BoxWithConstraints(modifier.fillMaxSize().onGloballyPositioned { window = it.boundsInWindow() }) {
        val margin = with(density) { 12.dp.toPx() }
        val width = (maxWidth - 24.dp).coerceIn(0.dp, 410.dp)
        val widthPx = with(density) { width.toPx() }
        val heightPx = constraints.maxHeight.toFloat()
        val maxX = constraints.maxWidth.toFloat()
        val hole = anchorInWindow?.let { anchor ->
            anchor.translate(-window.left, -window.top).inflate(margin / 2)
                .intersect(Rect(0f, 0f, maxX, heightPx))
                .takeUnless { it.isEmpty || window.isEmpty }
        }
        val cardX = ((hole?.center?.x ?: (maxX / 2)) - widthPx / 2)
            .coerceIn(margin.coerceAtMost(maxX), (maxX - widthPx - margin).coerceAtLeast(margin))
        val above = (hole?.top ?: 0f) - margin * 2
        val below = heightPx - (hole?.bottom ?: heightPx) - margin * 2
        val onTop = hole != null && above >= below
        val free = if (hole == null) heightPx - margin * 2 else maxOf(above, below)
        val usable = if (free >= with(density) { 140.dp.toPx() }) free else heightPx - margin * 2
        val showHole = hole?.takeIf { usable == free }
        val y = when {
            showHole == null -> (heightPx - cardHeight) / 2
            onTop -> showHole.top - cardHeight - margin
            else -> showHole.bottom + margin
        }.coerceIn(margin, (heightPx - cardHeight - margin).coerceAtLeast(margin))

        Canvas(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent().changes.forEach { it.consume() }
            }
        }) {
            val dim = colors.scrim.copy(alpha = 0.58f)
            if (showHole == null) drawRect(dim)
            else {
                clipRect(showHole.left, showHole.top, showHole.right, showHole.bottom, ClipOp.Difference) { drawRect(dim) }
                drawRoundRect(colors.primary, showHole.topLeft, Size(showHole.width, showHole.height),
                    CornerRadius(6.dp.toPx()), style = Stroke(2.dp.toPx()))
            }
        }
        Surface(
            Modifier.offset { IntOffset(cardX.roundToInt(), y.roundToInt()) }.width(width)
                .heightIn(max = with(density) { usable.coerceAtLeast(0f).toDp() })
                .onSizeChanged { cardHeight = it.height },
            shape = MaterialTheme.shapes.large,
            color = colors.surface,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.tour_progress, index + 1, count), style = MaterialTheme.typography.labelMedium)
                AnimatedContent(step, transitionSpec = { fadeIn() togetherWith fadeOut() }, contentKey = { it.id },
                    label = "tutorial step") { current ->
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(current.title), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(current.description), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onSkip, border = focusBorder(skipFocus), modifier = Modifier.focusRequester(skipFocus)
                        .onFocusChanged { if (it.isFocused) focused = skipFocus }) { Text(stringResource(R.string.tour_skip)) }
                    if (index > 0) TextButton(onClick = onBack, border = focusBorder(backFocus), modifier = Modifier.focusRequester(backFocus)
                        .onFocusChanged { if (it.isFocused) focused = backFocus }) { Text(stringResource(R.string.tour_back)) }
                    Button(onClick = onNext, border = focusBorder(nextFocus), modifier = Modifier.focusRequester(nextFocus)
                        .onFocusChanged { if (it.isFocused) focused = nextFocus }) {
                        Text(stringResource(if (index == count - 1) R.string.tour_finish else R.string.tour_next))
                    }
                }
            }
        }
    }
}
