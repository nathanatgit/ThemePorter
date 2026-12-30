package com.nathanhanapps.nebulathemestudio.ui

import com.nathanhanapps.nebulathemestudio.ui.liquid.GlassToggle
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nathanhanapps.nebulathemestudio.R
import dev.nebula.glass.Surface as GlassSurface
import dev.nebula.glass.ui.L

/** A top-level settings area that can be switched on and has its own glass look. */
data class StudioPart(
    val title: String,
    val subtitle: String,
    @DrawableRes val icon: Int,
    val color: Long,
    /** Surfaces the part's switch turns on and off. */
    val surfaces: List<GlassSurface>,
    /** The look edited for this part, or null when it always uses the shared look. */
    val scope: GlassSurface?,
) {
    companion object {
        val all: List<StudioPart> get() = listOf(
            StudioPart(L("Notification centre"), L("Notification cards and heads-up"), R.drawable.ic_bell, 0xFFFF453A,
                listOf(GlassSurface.NOTIFICATION), GlassSurface.NOTIFICATION),
            StudioPart(L("Control centre"), L("Quick setting tiles"), R.drawable.ic_tune, 0xFF8E8E93,
                listOf(GlassSurface.CONTROL_CENTER), GlassSurface.CONTROL_CENTER),
            StudioPart(L("Volume panel"), L("Volume flyout, music button and app volumes"), R.drawable.ic_volume, 0xFF0A84FF,
                listOf(GlassSurface.VOLUME), GlassSurface.VOLUME),
            StudioPart(L("Lock screen"), L("Clock, widgets, shortcuts and notifications"), R.drawable.ic_lock, 0xFF5E5CE6,
                listOf(GlassSurface.LOCK_CLOCK, GlassSurface.LOCK_WIDGET, GlassSurface.LOCK_SHORTCUT, GlassSurface.LOCK_CARD), GlassSurface.LOCK_WIDGET),
            StudioPart(L("Home widgets"), L("App widgets and the clock widget"), R.drawable.ic_widgets, 0xFF0A84FF,
                listOf(GlassSurface.HOME_WIDGET, GlassSurface.HOME_CLOCK), GlassSurface.HOME_WIDGET),
            StudioPart(L("Widget board"), L("Cards on the swipe-right board"), R.drawable.ic_board, 0xFFFF9F0A,
                listOf(GlassSurface.WIDGET_BOARD), GlassSurface.WIDGET_BOARD),
            StudioPart(L("Dock"), L("Panel behind the dock icons"), R.drawable.ic_dock, 0xFF30D158,
                listOf(GlassSurface.DOCK), GlassSurface.DOCK),
            StudioPart(L("Folders"), L("Folder tiles on the home screen"), R.drawable.ic_folder, 0xFF64D2FF,
                listOf(GlassSurface.FOLDER), GlassSurface.FOLDER),
            StudioPart(L("Long-press menu"), L("App and home screen menus"), R.drawable.ic_more, 0xFFBF5AF2,
                listOf(GlassSurface.POPUP), null),
            StudioPart(L("System apps (Experimental)"), L("Tab bars, search, buttons and menus in stock apps"), R.drawable.ic_phone, 0xFF30D158,
                listOf(GlassSurface.SYSTEM_APPS), GlassSurface.SYSTEM_APPS),
            StudioPart(L("Keyboard (Experimental)"), L("Liquid Glass keyboard sheet and keys in supported IMEs"), R.drawable.ic_keyboard, 0xFF5AC8FA,
                listOf(GlassSurface.KEYBOARD), GlassSurface.KEYBOARD),
        )

        fun forScope(s: GlassSurface?): StudioPart? = s?.let { scope -> all.firstOrNull { it.scope == scope.lookKey } }

        /** Individual switches shown inside a part with several surfaces. */
        fun surfaceLabel(s: GlassSurface): String = when (s) {
            GlassSurface.LOCK_CLOCK -> L("Clock and date")
            GlassSurface.LOCK_WIDGET -> L("Widgets")
            GlassSurface.LOCK_SHORTCUT -> L("Bottom shortcuts")
            GlassSurface.LOCK_CARD -> L("Notifications and player")
            GlassSurface.HOME_WIDGET -> L("App widgets")
            GlassSurface.HOME_CLOCK -> L("Clock widget")
            else -> L(s.title)
        }
    }
}

@Composable
fun StudioTopBar(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), contentDescription = L("Back")) }
        } else {
            Spacer(Modifier.width(16.dp))
        }
        Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        actions()
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 8.dp),
    )
}

/** Inset grouped list: rows separated by hairlines inside one rounded card. */
@Composable
fun GroupCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Column(content = content)
    }
}

@Composable
fun RowDivider() = HorizontalDivider(
    modifier = Modifier.padding(start = 64.dp),
    thickness = 0.6.dp,
    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
)

@Composable
fun IconBadge(@DrawableRes icon: Int, color: Long) {
    Box(
        Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).background(Color(color)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Color.White, modifier = Modifier.size(19.dp))
    }
}

/** One settings row: badge, title and subtitle, then a switch and/or a chevron. */
@Composable
fun SettingRow(
    title: String,
    subtitle: String? = null,
    @DrawableRes icon: Int? = null,
    badgeColor: Long = 0xFF0A84FF,
    checked: Boolean? = null,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    trailingText: String? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else if (onCheckedChange != null && checked != null) Modifier.clickable { onCheckedChange(!checked) } else Modifier)
            .heightIn(min = 60.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon != null) IconBadge(icon, badgeColor)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (trailingText != null) {
            Text(trailingText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        if (checked != null && onCheckedChange != null) GlassToggle(checked = checked, onCheckedChange = onCheckedChange)
        if (onClick != null) {
            Icon(painterResource(R.drawable.ic_chevron), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f), modifier = Modifier.size(20.dp))
        }
    }
}
