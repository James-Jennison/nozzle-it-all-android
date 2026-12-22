package com.nozzleitall.companion

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nozzleitall.design.NozzlePalette
import com.nozzleitall.design.NozzleStatusColors
import com.nozzleitall.design.NozzleTokens

/**
 * The companion's look, from the family's design tokens (design/tokens/nozzle.tokens.json, generated into
 * com.nozzleitall.design.NozzleTokens). The Owner chose this direction for the whole app on 16 December 2026: charcoal
 * surfaces with fine borders, the violet accent, print-orange for heat, small capital section labels and tabular
 * numbers. Screens ask for roles (MaterialTheme.colorScheme, LocalNia), never raw colours, except where a colour is
 * itself the information (a filament, a heat map).
 */
@Immutable
data class NiaLook(val palette: NozzlePalette, val status: NozzleStatusColors, val dark: Boolean)

val LocalNia = staticCompositionLocalOf { NiaLook(NozzleTokens.darkPalette, NozzleTokens.darkStatus, true) }

private fun scheme(p: NozzlePalette, dark: Boolean): ColorScheme {
    val tint = { c: Color, a: Float -> c.copy(alpha = a).compositeOver(p.surface) }
    return if (dark) darkColorScheme(
        primary = p.accent, onPrimary = p.onAccent, primaryContainer = tint(p.accent, 0.16f), onPrimaryContainer = p.accent,
        secondary = p.textMuted, onSecondary = p.background, secondaryContainer = p.surfaceRaised, onSecondaryContainer = p.text,
        tertiary = p.heat, onTertiary = p.background, tertiaryContainer = tint(p.heat, 0.16f), onTertiaryContainer = p.heat,
        background = p.background, onBackground = p.text, surface = p.background, onSurface = p.text,
        surfaceVariant = p.surfaceRaised, onSurfaceVariant = p.textMuted, surfaceTint = Color.Transparent,
        surfaceContainerLowest = p.surfaceSunken, surfaceContainerLow = p.surface, surfaceContainer = p.surface,
        surfaceContainerHigh = p.surfaceRaised, surfaceContainerHighest = p.surfaceRaised,
        outline = p.lineStrong, outlineVariant = p.line, error = p.danger, onError = p.onDanger,
        errorContainer = tint(p.danger, 0.14f), onErrorContainer = p.danger,
    ) else lightColorScheme(
        primary = p.accent, onPrimary = p.onAccent, primaryContainer = tint(p.accent, 0.10f), onPrimaryContainer = p.accent,
        secondary = p.textMuted, onSecondary = p.surface, secondaryContainer = p.surfaceRaised, onSecondaryContainer = p.text,
        tertiary = p.heat, onTertiary = p.surface, tertiaryContainer = tint(p.heat, 0.10f), onTertiaryContainer = p.heat,
        background = p.background, onBackground = p.text, surface = p.background, onSurface = p.text,
        surfaceVariant = p.surfaceRaised, onSurfaceVariant = p.textMuted, surfaceTint = Color.Transparent,
        surfaceContainerLowest = p.surface, surfaceContainerLow = p.surface, surfaceContainer = p.surface,
        surfaceContainerHigh = p.surfaceRaised, surfaceContainerHighest = p.surfaceRaised,
        outline = p.lineStrong, outlineVariant = p.line, error = p.danger, onError = p.onDanger,
        errorContainer = tint(p.danger, 0.10f), onErrorContainer = p.danger,
    )
}

private val NiaType = Typography().let { t ->
    t.copy(
        titleLarge = t.titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        titleSmall = t.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = t.labelLarge.copy(fontWeight = FontWeight.SemiBold),
    )
}

/** Numbers that line up: positions, temperatures, heights, percentages. */
val Numeric: FontFamily = FontFamily.Monospace

@Composable
fun NiaTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val look = if (dark) NiaLook(NozzleTokens.darkPalette, NozzleTokens.darkStatus, true) else NiaLook(NozzleTokens.lightPalette, NozzleTokens.lightStatus, false)
    androidx.compose.runtime.CompositionLocalProvider(LocalNia provides look) {
        MaterialTheme(colorScheme = scheme(look.palette, dark), typography = NiaType, content = content)
    }
}

/** A line under a page's title: a coloured dot and words, such as "Idle" or "Printing · cube.gcode · 42%". */
data class PageStatus(val color: Color, val words: String)

/** The colour of a shared printer state, by its word in the glossary (ready, printing, paused, error, offline...). */
@Composable
fun stateColor(id: String): Color = LocalNia.current.status.forState(id)

/**
 * Every page: a back arrow, the title, an optional status line, and the content in one scrolling column. [scroll]
 * false is for a page that scrolls its own parts (a page with tabs).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Page(title: String, back: (() -> Unit)? = null, status: PageStatus? = null, scroll: Boolean = true,
                  top: (@Composable ColumnScope.() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = {
        TopAppBar(colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background, scrolledContainerColor = MaterialTheme.colorScheme.background),
            title = {
                Column {
                    Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    status?.let { s ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(s.color))
                            Text(s.words, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            },
            navigationIcon = { if (back != null) IconButton(onClick = back, modifier = Modifier.testTag("back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } })
    }) { inner ->
        // The app draws behind the system bars (enableEdgeToEdge), so Android no longer resizes the window for the keyboard:
        // the page does it, by the keyboard's height less the bars already padded, and the field being typed in scrolls into view.
        Column(Modifier.padding(inner).consumeWindowInsets(inner).imePadding().fillMaxSize()) {
            top?.let { Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) { it() } }
            val body = Modifier.fillMaxSize().let { if (scroll) it.verticalScroll(rememberScrollState()) else it }.padding(horizontal = 16.dp).padding(bottom = 24.dp)
            Column(body, verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
        }
    }
}

/** A card: the surface colour with a fine border, an optional small-capitals label and a note at its right. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun NiaCard(modifier: Modifier = Modifier, label: String? = null, note: String? = null, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    val inner: @Composable () -> Unit = {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // The note goes under the label when the two do not fit on one line, as at a large text size.
            if (label != null || note != null) androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (label != null) SectionLabel(label, Modifier.align(Alignment.CenterVertically)) else Spacer(Modifier.size(0.dp))
                note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            content()
        }
    }
    if (onClick != null) Surface(onClick = onClick, shape = shape, color = MaterialTheme.colorScheme.surfaceContainer, border = border, modifier = modifier.fillMaxWidth()) { inner() }
    else Surface(shape = shape, color = MaterialTheme.colorScheme.surfaceContainer, border = border, modifier = modifier.fillMaxWidth()) { inner() }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) =
    Text(text.uppercase(), modifier, style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp, fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Words of lesser weight. */
@Composable
fun Muted(text: String, modifier: Modifier = Modifier) = Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Tabs as one rounded bar, the chosen one raised. Each wraps its words at a large text size rather than cutting them. */
@Composable
fun NiaTabs(items: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    // At a large text size the tabs keep their words whole and the bar scrolls sideways instead.
    val large = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
    Row(modifier.fillMaxWidth().let { if (large) it.horizontalScroll(rememberScrollState()) else it }.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp)).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEachIndexed { i, label ->
            val on = i == selected
            Box((if (large) Modifier else Modifier.weight(1f)).heightIn(min = 40.dp).clip(RoundedCornerShape(10.dp))
                .background(if (on) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
                .let { if (on) it.border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp)) else it }
                .clickable(role = Role.Tab) { onSelect(i) }.semantics { this.selected = on }.padding(horizontal = if (large) 14.dp else 4.dp, vertical = 8.dp).testTag("tab-$i"),
                contentAlignment = Alignment.Center) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** A note with an icon: [tone] warn (amber), bad (red) or good (teal). */
enum class Tone2 { GOOD, WARN, BAD }

@Composable
fun NiaNote(tone: Tone2, title: String?, text: String, modifier: Modifier = Modifier, icon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    val look = LocalNia.current
    val c = when (tone) { Tone2.GOOD -> look.status.ready; Tone2.WARN -> look.status.paused; Tone2.BAD -> look.palette.danger }
    Surface(shape = RoundedCornerShape(14.dp), color = c.copy(alpha = if (look.dark) 0.10f else 0.08f), border = BorderStroke(1.dp, c.copy(alpha = 0.35f)), modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
            Icon(icon ?: when (tone) { Tone2.GOOD -> Icons.Filled.CheckCircle; Tone2.WARN -> Icons.Filled.Lock; Tone2.BAD -> Icons.Filled.Error }, null, tint = c, modifier = Modifier.size(20.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                title?.let { Text(it, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface) }
                Text(text, style = MaterialTheme.typography.bodyMedium, color = if (title == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
