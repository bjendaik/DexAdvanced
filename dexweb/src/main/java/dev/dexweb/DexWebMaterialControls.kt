package dev.dexweb

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.dexadvanced.lab.HoverTooltip
import com.dexadvanced.lab.R as AppR
import java.util.function.Consumer

class Material3ToggleRow(
    context: Context,
    dark: Boolean,
    label: String,
    tooltip: String,
    initialChecked: Boolean,
    private val onUserToggle: Consumer<Boolean>,
) {
    private var checkedState by mutableStateOf(initialChecked)
    private var enabledState by mutableStateOf(true)
    private val composeView = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
            val colors = remember(dark) { dexWebColors(context, dark) }
            MaterialTheme(colorScheme = colors) {
                val rowContent: @androidx.compose.runtime.Composable () -> Unit = {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .toggleable(
                                value = checkedState,
                                enabled = enabledState,
                                role = Role.Switch,
                                onValueChange = { next ->
                                    checkedState = next
                                    onUserToggle.accept(next)
                                },
                            )
                            .padding(horizontal = 2.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = label,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (enabledState) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                            },
                        )
                        Switch(
                            checked = checkedState,
                            onCheckedChange = null,
                            enabled = enabledState,
                        )
                    }
                }
                if (tooltip.isNotEmpty()) {
                    HoverTooltip(tooltip) { rowContent() }
                } else {
                    rowContent()
                }
            }
        }
    }

    fun view(): View = composeView

    fun isChecked(): Boolean = checkedState

    /** Syncs visual state from server/draft without invoking [onUserToggle]. */
    fun setChecked(checked: Boolean) {
        if (checkedState != checked) checkedState = checked
    }

    fun setEnabled(enabled: Boolean) {
        if (enabledState != enabled) enabledState = enabled
    }

    fun dispose() {
        composeView.disposeComposition()
    }
}

object DexWebMaterialControls {
    @JvmStatic
    fun toggle(
        container: LinearLayout,
        dark: Boolean,
        label: String,
        tooltip: String,
        checked: Boolean,
        topMarginDp: Int,
        onUserToggle: Consumer<Boolean>,
    ): Material3ToggleRow {
        val control = Material3ToggleRow(container.context, dark, label, tooltip, checked, onUserToggle)
        val params = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        if (topMarginDp > 0) {
            params.topMargin = Math.round(topMarginDp * container.context.resources.displayMetrics.density)
        }
        container.addView(control.view(), params)
        return control
    }
}

private fun dexWebColors(context: Context, dark: Boolean): ColorScheme {
    val configuration = Configuration(context.resources.configuration).apply {
        val nightMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
    }
    val palette = context.createConfigurationContext(configuration)
    fun color(id: Int) = Color(palette.getColor(id))
    val base = if (dark) {
        darkColorScheme(background = Color(0xFF0C1019), onBackground = Color.White)
    } else {
        lightColorScheme(background = Color(0xFFEFF3FA), onBackground = Color.Black)
    }
    return base.copy(
        primary = color(AppR.color.dex_primary),
        onPrimary = color(AppR.color.dex_on_primary),
        primaryContainer = color(AppR.color.dex_primary_container),
        onPrimaryContainer = color(AppR.color.dex_on_primary_container),
        secondaryContainer = color(AppR.color.dex_secondary_container),
        onSecondaryContainer = color(AppR.color.dex_on_secondary_container),
        surface = color(AppR.color.dex_surface),
        onSurface = color(AppR.color.dex_on_surface),
        surfaceContainer = color(AppR.color.dex_surface_container),
        surfaceContainerHigh = color(AppR.color.dex_surface_container),
        surfaceContainerHighest = color(AppR.color.dex_surface_variant),
        surfaceVariant = color(AppR.color.dex_surface_variant),
        onSurfaceVariant = color(AppR.color.dex_on_surface_variant),
        outline = color(AppR.color.dex_outline),
        outlineVariant = color(AppR.color.dex_outline_variant),
    )
}
