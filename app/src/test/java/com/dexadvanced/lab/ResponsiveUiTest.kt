package com.dexadvanced.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResponsiveUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * Reproduces the exact bug fixed in ChargingPanel: passing Modifier.weight(1f) inside a
     * HoverTooltip wrapper leaves RowScope seeing an unweighted Box, which expands to full width
     * and crushes the sibling Charge Limit card to 0.dp on wide DeX windows.
     */
    @Test
    @Config(qualifiers = "w1000dp-h700dp")
    fun legacyWeightInsideTooltipCrushesSiblingCardWhereasResponsiveTwoColumnKeepsBothVisible() {
        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    // Legacy broken pattern (what failed in DeX wide window):
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        HoverTooltip("power tip") {
                            Card(Modifier.weight(1f).fillMaxWidth().testTag("legacy_power")) {
                                Text("Battery power", Modifier.padding(16.dp))
                            }
                        }
                        Card(Modifier.weight(1f).fillMaxWidth().testTag("legacy_limit")) {
                            Text("Charge limit", Modifier.padding(16.dp))
                        }
                    }

                    // Standardized fix used by ChargingPanel:
                    ResponsiveTwoColumn(
                        breakpoint = 740.dp,
                        first = {
                            HoverTooltip("power tip") {
                                Card(Modifier.fillMaxWidth().testTag("fixed_power")) {
                                    Text("Battery power", Modifier.padding(22.dp))
                                }
                            }
                        },
                        second = {
                            Card(Modifier.fillMaxWidth().testTag("fixed_limit")) {
                                Column(Modifier.padding(17.dp)) {
                                    Text("Charge limit")
                                    Slider(value = 80f, onValueChange = {}, valueRange = 60f..95f, modifier = Modifier.testTag("fixed_slider"))
                                    Switch(checked = false, onCheckedChange = null, modifier = Modifier.testTag("fixed_switch"))
                                    OutlinedButton(onClick = {}, modifier = Modifier.fillMaxWidth().testTag("fixed_button")) {
                                        Text("Enable charge limit")
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }

        val brokenSibling = composeRule.onNodeWithTag("legacy_limit").getBoundsInRoot()
        assertEquals("Legacy pattern must reproduce 0.dp crushed sibling", 0.dp, brokenSibling.width)

        val fixedPower = composeRule.onNodeWithTag("fixed_power").assertIsDisplayed().getBoundsInRoot()
        val fixedLimit = composeRule.onNodeWithTag("fixed_limit").assertIsDisplayed().getBoundsInRoot()
        assertTrue("Expected positive power card width, got $fixedPower", fixedPower.width > 300.dp)
        assertTrue("Expected positive protection card width, got $fixedLimit", fixedLimit.width > 300.dp)
        assertTrue("Expected side-by-side placement: $fixedPower vs $fixedLimit", fixedLimit.left >= fixedPower.right)
        composeRule.onNodeWithTag("fixed_slider").assertIsDisplayed()
        composeRule.onNodeWithTag("fixed_switch").assertIsDisplayed()
        composeRule.onNodeWithTag("fixed_button").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun responsiveTwoColumnStacksVerticallyBelowBreakpoint() {
        composeRule.setContent {
            MaterialTheme {
                ResponsiveTwoColumn(
                    breakpoint = 740.dp,
                    first = { Card(Modifier.fillMaxWidth().testTag("first")) { Text("First card", Modifier.padding(16.dp)) } },
                    second = { Card(Modifier.fillMaxWidth().testTag("second")) { Text("Second card", Modifier.padding(16.dp)) } },
                )
            }
        }
        val firstNarrow = composeRule.onNodeWithTag("first").assertIsDisplayed().getBoundsInRoot()
        val secondNarrow = composeRule.onNodeWithTag("second").assertIsDisplayed().getBoundsInRoot()
        assertTrue("Expected vertical stacking below breakpoint: first=$firstNarrow second=$secondNarrow", secondNarrow.top >= firstNarrow.bottom)
        assertTrue(firstNarrow.width > 250.dp && secondNarrow.width > 250.dp)
    }

    @Test
    @Config(qualifiers = "w900dp-h360dp")
    fun shortHeightAndLargeFontScalePreserveControlsInScrollablePage() {
        composeRule.setContent {
            val density = LocalDensity.current
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ResponsiveTwoColumn(
                            breakpoint = 740.dp,
                            first = { Card(Modifier.fillMaxWidth().testTag("short_power")) { Text("18.4 W", Modifier.padding(16.dp)) } },
                            second = {
                                Card(Modifier.fillMaxWidth().testTag("short_limit")) {
                                    Column(Modifier.padding(16.dp)) {
                                        Text("Charge limit")
                                        OutlinedButton(onClick = {}, modifier = Modifier.fillMaxWidth().testTag("short_btn")) {
                                            Text("Enable")
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
        val power = composeRule.onNodeWithTag("short_power").assertIsDisplayed().getBoundsInRoot()
        val limit = composeRule.onNodeWithTag("short_limit").assertIsDisplayed().getBoundsInRoot()
        assertTrue(power.width > 250.dp && limit.width > 250.dp && limit.height > 60.dp)
        composeRule.onNodeWithTag("short_btn").assertExists()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun responsiveActionRowWrapsButtonsUnderNarrowWidthAndLargeFont() {
        composeRule.setContent {
            val density = LocalDensity.current
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                    Box(Modifier.width(240.dp)) {
                        ResponsiveActionRow(Modifier.fillMaxWidth()) {
                            Button(onClick = {}, modifier = Modifier.width(150.dp).testTag("btn_1")) {
                                Text("Toggle High Refresh Rate")
                            }
                            Button(onClick = {}, modifier = Modifier.width(150.dp).testTag("btn_2")) {
                                Text("Open Display Control Settings")
                            }
                        }
                    }
                }
            }
        }
        val first = composeRule.onNodeWithTag("btn_1").getBoundsInRoot()
        val second = composeRule.onNodeWithTag("btn_2").getBoundsInRoot()
        assertTrue("Expected buttons to wrap onto a second row: first=$first second=$second", second.top >= first.bottom)
        assertTrue(second.width > 100.dp)
    }
}
