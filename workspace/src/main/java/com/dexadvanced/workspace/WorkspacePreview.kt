package com.dexadvanced.workspace

import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@DrawableRes
internal fun WorkspaceIcon.drawableRes(): Int = when (this) {
    WorkspaceIcon.WORK -> R.drawable.ic_ws_work
    WorkspaceIcon.CODE -> R.drawable.ic_ws_code
    WorkspaceIcon.MEDIA -> R.drawable.ic_ws_media
    WorkspaceIcon.STUDY -> R.drawable.ic_ws_study
    WorkspaceIcon.DESIGN -> R.drawable.ic_ws_design
    WorkspaceIcon.TERMINAL -> R.drawable.ic_ws_terminal
    WorkspaceIcon.CHAT -> R.drawable.ic_ws_chat
    WorkspaceIcon.GENERAL -> R.drawable.ic_ws_general
}

@StringRes
internal fun WorkspaceIcon.labelRes(): Int = when (this) {
    WorkspaceIcon.WORK -> R.string.ws_icon_work
    WorkspaceIcon.CODE -> R.string.ws_icon_code
    WorkspaceIcon.MEDIA -> R.string.ws_icon_media
    WorkspaceIcon.STUDY -> R.string.ws_icon_study
    WorkspaceIcon.DESIGN -> R.string.ws_icon_design
    WorkspaceIcon.TERMINAL -> R.string.ws_icon_terminal
    WorkspaceIcon.CHAT -> R.string.ws_icon_chat
    WorkspaceIcon.GENERAL -> R.string.ws_icon_general
}

@StringRes
internal fun WindowLayoutType.labelRes(): Int = when (this) {
    WindowLayoutType.FULLSCREEN -> R.string.ws_layout_fullscreen
    WindowLayoutType.TWO_COLUMNS -> R.string.ws_layout_two_columns
    WindowLayoutType.THREE_COLUMNS -> R.string.ws_layout_three_columns
    WindowLayoutType.ONE_MAIN_TWO_SECONDARY -> R.string.ws_layout_one_main_two_secondary
    WindowLayoutType.FOUR_WINDOWS -> R.string.ws_layout_four_windows
    WindowLayoutType.CUSTOM -> R.string.ws_layout_custom
}

@StringRes
internal fun DisplayKind.labelRes(): Int = when (this) {
    DisplayKind.WIRED_DEX -> R.string.ws_display_kind_wired
    DisplayKind.WIRELESS_DEX -> R.string.ws_display_kind_wireless
    DisplayKind.VIRTUAL -> R.string.ws_display_kind_virtual
    DisplayKind.PHONE -> R.string.ws_display_kind_phone
    DisplayKind.UNKNOWN -> R.string.ws_display_kind_virtual
}

@Composable
internal fun AppIconImage(
    packageName: String,
    className: String,
    label: String,
    size: Dp = 28.dp,
    unavailable: Boolean = false,
) {
    val context = LocalContext.current
    val key = "$packageName/$className"
    var bitmap by remember(key) { mutableStateOf<Bitmap?>(WorkspaceAppCatalog.cachedIcon(key)) }

    LaunchedEffect(key) {
        if (bitmap == null) {
            bitmap = WorkspaceAppCatalog.loadIcon(context, packageName, className)
        }
    }

    val shape = RoundedCornerShape(6.dp)
    if (bitmap != null) {
        Image(
            bitmap = bitmap!!.asImageBitmap(),
            contentDescription = label,
            modifier = Modifier
                .size(size)
                .clip(shape),
            alpha = if (unavailable) 0.45f else 1f,
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(
                    if (unavailable) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.secondaryContainer,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label.trim().take(1).uppercase().ifEmpty { "?" },
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = if (unavailable) MaterialTheme.colorScheme.onErrorContainer
                else MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

/**
 * Aspect-ratio-accurate window layout preview matching the target display.
 * - Preset layouts: tapping a region lets the user assign/swap an app in that region.
 * - Custom layout: supports dragging each window to move and dragging the bottom-right corner
 *   handle to resize, strictly clamped within the work area `[0..1]`.
 */
@Composable
internal fun WorkspaceLayoutPreview(
    profile: WorkspaceProfile,
    plan: WorkspaceLayoutEngine.LayoutPlan,
    aspectRatio: Float,
    cardBorder: Color,
    appStatuses: Map<String, AppInstallStatus>,
    onSlotClick: (slotIndex: Int) -> Unit,
    onCustomAppClick: (WorkspaceAppEntry) -> Unit,
    onCustomBoundsChange: (componentKey: String, NormalizedRect) -> Unit,
) {
    val safeRatio = aspectRatio.coerceIn(0.45f, 2.5f)
    val isCustom = profile.layoutType == WindowLayoutType.CUSTOM

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp, max = 340.dp),
            contentAlignment = Alignment.Center,
        ) {
            val availW = maxWidth
            val availH = maxHeight.coerceAtMost(340.dp)
            val fittedW: Dp
            val fittedH: Dp
            if (availW / availH > safeRatio) {
                fittedH = availH
                fittedW = (availH * safeRatio).coerceAtMost(availW)
            } else {
                fittedW = availW
                fittedH = (availW / safeRatio).coerceAtMost(availH)
            }

            Surface(
                modifier = Modifier.size(fittedW, fittedH),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, cardBorder),
            ) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(6.dp),
                ) {
                    val density = LocalDensity.current
                    val canvasWidthPx = with(density) { maxWidth.toPx().coerceAtLeast(1f) }
                    val canvasHeightPx = with(density) { maxHeight.toPx().coerceAtLeast(1f) }

                    if (plan.slots.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.ws_empty_apps),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        plan.slots.forEach { slot ->
                            val rect = slot.normalizedRect
                            val leftPx = (rect.left * canvasWidthPx).roundToInt()
                            val topPx = (rect.top * canvasHeightPx).roundToInt()
                            val widthDp = with(density) { (rect.width * canvasWidthPx).toDp().coerceAtLeast(28.dp) }
                            val heightDp = with(density) { (rect.height * canvasHeightPx).toDp().coerceAtLeast(28.dp) }

                            val app = slot.app
                            val unavailable = app != null && appStatuses[app.componentKey] == AppInstallStatus.UNINSTALLED
                            val latestRect by rememberUpdatedState(rect)
                            val latestOnBoundsChange by rememberUpdatedState(onCustomBoundsChange)

                            var activeDragRect by remember(app?.componentKey, isCustom) { mutableStateOf<NormalizedRect?>(null) }
                            val renderRect = activeDragRect ?: rect
                            val renderLeftPx = (renderRect.left * canvasWidthPx).roundToInt()
                            val renderTopPx = (renderRect.top * canvasHeightPx).roundToInt()
                            val renderWidthDp = with(density) { (renderRect.width * canvasWidthPx).toDp().coerceAtLeast(28.dp) }
                            val renderHeightDp = with(density) { (renderRect.height * canvasHeightPx).toDp().coerceAtLeast(28.dp) }

                            val boxModifier = Modifier
                                .offset { IntOffset(if (isCustom) renderLeftPx else leftPx, if (isCustom) renderTopPx else topPx) }
                                .size(if (isCustom) renderWidthDp else widthDp, if (isCustom) renderHeightDp else heightDp)
                                .padding(2.dp)

                            val containerColor = when {
                                unavailable -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                                app != null -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                                else -> MaterialTheme.colorScheme.surface.copy(alpha = 0.75f)
                            }
                            val borderColor = when {
                                unavailable -> MaterialTheme.colorScheme.error
                                app != null -> MaterialTheme.colorScheme.primary
                                else -> cardBorder
                            }

                            Box(
                                modifier = boxModifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(containerColor)
                                    .border(1.dp, borderColor, RoundedCornerShape(8.dp))
                                    .then(
                                        if (isCustom && app != null) {
                                            Modifier.pointerInput(app.componentKey, canvasWidthPx, canvasHeightPx) {
                                                detectDragGestures(
                                                    onDragStart = { activeDragRect = latestRect },
                                                    onDragEnd = {
                                                        activeDragRect?.let { latestOnBoundsChange(app.componentKey, it) }
                                                        activeDragRect = null
                                                    },
                                                    onDragCancel = { activeDragRect = null },
                                                    onDrag = { change, dragAmount ->
                                                        change.consume()
                                                        val base = activeDragRect ?: latestRect
                                                        val moved = WorkspaceLayoutEngine.moveCustomRect(
                                                            base,
                                                            dxFrac = dragAmount.x / canvasWidthPx,
                                                            dyFrac = dragAmount.y / canvasHeightPx,
                                                        )
                                                        activeDragRect = moved
                                                    },
                                                )
                                            }
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .clickable {
                                        if (isCustom && app != null) {
                                            onCustomAppClick(app)
                                        } else if (!isCustom) {
                                            onSlotClick(slot.slotIndex)
                                        }
                                    },
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(6.dp),
                                    verticalArrangement = Arrangement.Center,
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    if (app != null) {
                                        AppIconImage(
                                            packageName = app.packageName,
                                            className = app.className,
                                            label = app.label,
                                            size = if (renderHeightDp < 72.dp || renderWidthDp < 72.dp) 18.dp else 24.dp,
                                            unavailable = unavailable,
                                        )
                                        if (renderHeightDp >= 52.dp) {
                                            Spacer(Modifier.height(3.dp))
                                            Text(
                                                text = app.label,
                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                color = if (unavailable) MaterialTheme.colorScheme.onErrorContainer
                                                else MaterialTheme.colorScheme.onPrimaryContainer,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                textAlign = TextAlign.Center,
                                            )
                                        }
                                    } else {
                                        Text(
                                            text = stringResource(R.string.ws_slot_label, slot.slotIndex + 1),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (renderHeightDp >= 56.dp) {
                                            Text(
                                                text = stringResource(R.string.ws_slot_empty),
                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }

                                // Bottom-right resize handle in Custom layout mode
                                if (isCustom && app != null) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .size(18.dp)
                                            .padding(2.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primary)
                                            .pointerInput(app.componentKey, canvasWidthPx, canvasHeightPx) {
                                                detectDragGestures(
                                                    onDragStart = { activeDragRect = latestRect },
                                                    onDragEnd = {
                                                        activeDragRect?.let { latestOnBoundsChange(app.componentKey, it) }
                                                        activeDragRect = null
                                                    },
                                                    onDragCancel = { activeDragRect = null },
                                                    onDrag = { change, dragAmount ->
                                                        change.consume()
                                                        val base = activeDragRect ?: latestRect
                                                        val resized = WorkspaceLayoutEngine.resizeCustomRect(
                                                            base,
                                                            dRightFrac = dragAmount.x / canvasWidthPx,
                                                            dBottomFrac = dragAmount.y / canvasHeightPx,
                                                        )
                                                        activeDragRect = resized
                                                    },
                                                )
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.onPrimary),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (isCustom && profile.apps.isNotEmpty()) {
            Text(
                text = stringResource(R.string.ws_custom_hint_drag),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
