package com.nathanhanapps.nebulathemestudio.ui.liquid

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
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

/*
 * Kyant's controls build their drag animation once and keep the first `value` / `selected` lambda and callback they
 * get (they watch the value through `snapshotFlow`). A plain lambda over this call's parameters would freeze them at
 * their first values: the thumb never moved while the percentage did, and callbacks wrote stale looks back. These
 * wrappers pass lambdas that read State, so the controls always see the current value and callback.
 */

/** An iOS 26 Liquid Glass switch ([LiquidToggle]) in place of the Material one. */
@Composable
fun GlassToggle(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val isOn by rememberUpdatedState(checked)
    val isEnabled by rememberUpdatedState(enabled)
    val onChange by rememberUpdatedState(onCheckedChange)
    LiquidToggle(
        selected = { isOn },
        onSelect = { if (isEnabled) onChange(it) },
        backdrop = LocalGlassBackdrop.current,
        modifier = if (enabled) modifier else modifier.alpha(0.38f),
    )
}

/** A Liquid Glass slider ([LiquidSlider]) over [range]. */
@Composable
fun GlassSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    range: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
) {
    val current by rememberUpdatedState(value.coerceIn(range))
    val onChange by rememberUpdatedState(onValueChange)
    LiquidSlider(
        value = { current },
        onValueChange = { onChange(it) },
        valueRange = range,
        visibilityThreshold = (range.endInclusive - range.start) / 1000f,
        backdrop = LocalGlassBackdrop.current,
        modifier = modifier,
    )
}

/** [GlassSlider] for whole numbers. */
@Composable
fun GlassIntSlider(value: Int, onValueChange: (Int) -> Unit, range: IntRange, modifier: Modifier = Modifier) =
    GlassSlider(
        value = value.toFloat(),
        onValueChange = { onValueChange(it.roundToInt().coerceIn(range.first, range.last)) },
        range = range.first.toFloat()..range.last.toFloat(),
        modifier = modifier,
    )
