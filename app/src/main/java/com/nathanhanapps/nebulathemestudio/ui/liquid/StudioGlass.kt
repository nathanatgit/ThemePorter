package com.nathanhanapps.nebulathemestudio.ui.liquid

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import com.kyant.backdrop.Backdrop
import kotlin.math.roundToInt

/**
 * What the app's own glass controls refract: the page background, drawn as a layer behind every page. Never the
 * page content they sit in (glass sampling a layer that contains itself would draw itself recursively).
 */
val LocalGlassBackdrop = staticCompositionLocalOf<Backdrop> { error("No glass backdrop: StudioApp provides it") }

/** An iOS 26 Liquid Glass switch ([LiquidToggle]) in place of the Material one. */
@Composable
fun GlassToggle(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) =
    LiquidToggle(
        selected = { checked },
        onSelect = { if (enabled) onCheckedChange(it) },
        backdrop = LocalGlassBackdrop.current,
        modifier = if (enabled) modifier else modifier.alpha(0.38f),
    )

/** A Liquid Glass slider ([LiquidSlider]) over [range]. */
@Composable
fun GlassSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    range: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
) = LiquidSlider(
    value = { value.coerceIn(range) },
    onValueChange = onValueChange,
    valueRange = range,
    visibilityThreshold = (range.endInclusive - range.start) / 1000f,
    backdrop = LocalGlassBackdrop.current,
    modifier = modifier,
)

/** [GlassSlider] for whole numbers. */
@Composable
fun GlassIntSlider(value: Int, onValueChange: (Int) -> Unit, range: IntRange, modifier: Modifier = Modifier) =
    GlassSlider(
        value = value.toFloat(),
        onValueChange = { onValueChange(it.roundToInt().coerceIn(range.first, range.last)) },
        range = range.first.toFloat()..range.last.toFloat(),
        modifier = modifier,
    )
