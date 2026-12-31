package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.ActiveLanguage
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.CompositionLocalProvider
import android.graphics.drawable.ColorDrawable
import android.view.Window
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import io.github.gamesbyian.chunks.model.EnvironmentHue

/**
 * Chunks colour tokens. Accents are the printed "brand essence" values in
 * docs/design/svg/palettes/palette-tokens.json (orange/red from the type
 * hierarchy sheet). Every accent fill carries [OnAccent] text, which passes
 * WCAG AA on all of them (contrast-audit.md); plain surfaces carry [Text].
 * Colour never stands alone for state: labels and semantics stay.
 */
/** One complete set of tokens. Accents double as text and as fills behind [onAccent]. */
internal class ChunksPalette(
    val pink: Color,
    val purple: Color,
    val purpleLight: Color,
    val blue: Color,
    val yellow: Color,
    val green: Color,
    val cyan: Color,
    val orange: Color,
    val red: Color,
    val background: Color,
    /** The ground that cards scroll over, set apart from both [background] and [surface]. */
    val canvas: Color,
    val trough: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val muted: Color,
    val outline: Color,
    val progressEdge: Color,
    val progressSlot: Color,
    val text: Color,
    val textSecondary: Color,
    val onAccent: Color
) {
    private val readableHues by lazy { EnvironmentHue.entries.map { readable(hue(it)) } }

    fun readableHue(hue: EnvironmentHue): Color = readableHues[hue.ordinal]

    /** Error text can stand on the canvas as well as on a card. */
    val error: Color by lazy { readable(red, listOf(background, canvas, surface, surfaceRaised)) }

    fun hue(hue: EnvironmentHue): Color = when (hue) {
        EnvironmentHue.CYAN -> cyan
        EnvironmentHue.BLUE -> blue
        EnvironmentHue.PINK -> pink
        EnvironmentHue.GREEN -> green
        EnvironmentHue.ORANGE -> orange
        EnvironmentHue.PURPLE -> purple
        EnvironmentHue.LAVENDER -> purpleLight
        EnvironmentHue.YELLOW -> yellow
        EnvironmentHue.RED -> red
    }

    /** Move toward the palette's text only as far as readability on every surface requires. */
    private fun readable(color: Color, grounds: List<Color> = listOf(background, surface, surfaceRaised)): Color {
        var share = 0f
        while (share < 1f) {
            val shown = lerp(color, text, share)
            if (grounds.all { contrast(shown, it) >= 4.5f }) return shown
            share += .05f
        }
        return text
    }
}

internal val ChunksDarkPalette = ChunksPalette(
    pink = Color(0xFFFF4EC4),
    purple = Color(0xFFA56BFF),
    purpleLight = Color(0xFFC4A2FF),
    blue = Color(0xFF3B82FF),
    yellow = Color(0xFFFFD93D),
    green = Color(0xFF22D97A),
    cyan = Color(0xFF00D4FF),
    orange = Color(0xFFFF8A3D),
    red = Color(0xFFFF4E5C),
    background = Color(0xFF0B0F17),
    canvas = Color(0xFF383E4B),
    trough = Color(0xFF05070C),
    surface = Color(0xFF1A1F2B),
    surfaceRaised = Color(0xFF232A39),
    muted = Color(0xFF2E3647),
    outline = Color(0xFF4A5468),
    progressEdge = Color(0xFF7A8599),
    progressSlot = Color(0xFF343D4E),
    text = Color(0xFFF8FAFC),
    textSecondary = Color(0xFFB8C0CF),
    onAccent = Color(0xFF0B0F17)
)

/** The same hues deepened, so each stays readable as text on light surfaces and behind white text. */
internal val ChunksLightPalette = ChunksPalette(
    pink = Color(0xFFA00F74),
    purple = Color(0xFF6A35C2),
    purpleLight = Color(0xFF5B2AAE),
    blue = Color(0xFF1650B8),
    yellow = Color(0xFF6B5000),
    green = Color(0xFF0A5F35),
    cyan = Color(0xFF00586E),
    orange = Color(0xFF85390A),
    red = Color(0xFFA81E2C),
    background = Color(0xFFF6F7FB),
    canvas = Color(0xFFDFE4EC),
    trough = Color(0xFFE4E8F0),
    surface = Color(0xFFFFFFFF),
    surfaceRaised = Color(0xFFECEFF5),
    muted = Color(0xFFDDE2EC),
    outline = Color(0xFF6F7A8F),
    progressEdge = Color(0xFF667085),
    progressSlot = Color(0xFFC6CEDC),
    text = Color(0xFF0F1420),
    textSecondary = Color(0xFF434C5E),
    onAccent = Color(0xFFFFFFFF)
)

internal object ChunksColors {
    /** Set by [ChunksTheme] only. Snapshot state: every reader follows the applied theme. */
    var palette by mutableStateOf(ChunksDarkPalette)

    val Pink: Color get() = palette.pink
    val Purple: Color get() = palette.purple
    /** Text-safe purple (5.7:1 even on [Muted]); filled controls carry [OnAccent]. */
    val PurpleLight: Color get() = palette.purpleLight
    val Blue: Color get() = palette.blue
    val Yellow: Color get() = palette.yellow
    val Green: Color get() = palette.green
    val Cyan: Color get() = palette.cyan
    val Orange: Color get() = palette.orange
    val Red: Color get() = palette.red
    val Background: Color get() = palette.background
    /** The one scrolling ground of Transfers, Options and every other screen; see [chunkCanvas]. */
    val Canvas: Color get() = palette.canvas
    /** Recessed fill behind segmented progress. */
    val Trough: Color get() = palette.trough
    val Surface: Color get() = palette.surface
    val SurfaceRaised: Color get() = palette.surfaceRaised
    val Muted: Color get() = palette.muted
    val Outline: Color get() = palette.outline
    /**
     * Progress track edge, at least 3:1 on every surface in both palettes. The unfilled part
     * of a bar must stay perceivable (WCAG 1.4.11) so the whole length reads.
     */
    val ProgressEdge: Color get() = palette.progressEdge
    /** Dark (or light) bed that holds the progress chunks. */
    val ProgressTrack: Color get() = palette.trough
    /** A chunk that is not complete yet. */
    val ProgressSlot: Color get() = palette.progressSlot
    val Text: Color get() = palette.text
    /** At least 6.6:1 on every surface in both palettes: AA everywhere. */
    val TextSecondary: Color get() = palette.textSecondary
    val OnAccent: Color get() = palette.onAccent
}

/**
 * The colours of removing a transfer, the same in every place and theme. Neither says good or bad: the pink one keeps the
 * downloaded files and the yellow one deletes them too. Only actions that remove a transfer use them.
 */
internal object RemovalColours {
    val Keep = Color(0xFFFF4EC4)
    val WithData = Color(0xFFFFD93D)
    val Ink = Color(0xFF05070C)

    /** For a confirming button; unavailable ones keep Material's own look. */
    @Composable
    fun button(files: Boolean) = androidx.compose.material3.ButtonDefaults.buttonColors(
        containerColor = if (files) WithData else Keep, contentColor = Ink)
}

/** Client colours are saved as hues; the shown shade follows the theme. */
internal val EnvironmentHue.displayColor: Color get() = ChunksColors.palette.hue(this)

internal val ChunksDisplayFamily = FontFamily(Font(R.font.chunks_extrabold, weight = FontWeight.ExtraBold))

private fun display(size: Int, line: Int) = TextStyle(
    fontFamily = ChunksDisplayFamily, fontWeight = FontWeight.ExtraBold,
    fontSize = size.sp, lineHeight = line.sp,
    // Measured optical preset in chunks-font-metrics.json (800/display).
    letterSpacing = (-0.0067).em
)

/**
 * Headings use the Chunks display face; running text and dense labels keep
 * the platform sans so long sentences, paths and numbers stay readable at
 * 200% text.
 */
private val ChunksTypography = Typography().let { base ->
    base.copy(
        displayLarge = display(48, 54), displayMedium = display(40, 46), displaySmall = display(34, 40),
        headlineLarge = display(30, 36), headlineMedium = display(26, 32), headlineSmall = display(23, 29),
        titleLarge = display(21, 27), titleMedium = display(17, 23),
        titleSmall = base.titleSmall.copy(fontWeight = FontWeight.Bold),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.Bold)
    )
}

/**
 * Transfer names are often long release names, so they use the readable sans.
 * The display face stays for short section headings.
 */
internal val TransferTitleStyle = Typography().titleMedium.copy(
    fontWeight = FontWeight.Bold, fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = 0.sp)

private val ChunksShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

private fun chunksColorScheme(c: ChunksPalette, accent: Color) = (if (c === ChunksLightPalette) lightColorScheme() else darkColorScheme()).copy(
    primary = accent, onPrimary = c.onAccent,
    primaryContainer = c.purple, onPrimaryContainer = c.onAccent,
    secondary = c.cyan, onSecondary = c.onAccent,
    // Selected chips/tabs and tonal buttons: light purple with near-black text,
    // as in the design sheet's tab bar (9.1:1).
    secondaryContainer = accent, onSecondaryContainer = c.onAccent,
    tertiary = c.green, onTertiary = c.onAccent,
    tertiaryContainer = c.green, onTertiaryContainer = c.onAccent,
    background = c.background, onBackground = c.text,
    surface = c.background, onSurface = c.text,
    surfaceVariant = c.muted, onSurfaceVariant = c.textSecondary,
    surfaceContainerLowest = c.background, surfaceContainerLow = c.surface,
    surfaceContainer = c.surface, surfaceContainerHigh = c.surfaceRaised,
    // Material's filled Card uses this: keep cards at the reference card tone.
    surfaceContainerHighest = c.surface,
    inverseSurface = c.text, inverseOnSurface = c.onAccent,
    // Borders of controls also stand directly on the canvas, where the quieter outline would disappear.
    outline = c.progressEdge, outlineVariant = c.muted,
    error = c.error, onError = c.onAccent,
    errorContainer = c.red, onErrorContainer = c.onAccent
)

@Composable
internal fun ChunksTheme(
    theme: AppTheme = AppTheme.DARK,
    window: Window? = null,
    content: @Composable () -> Unit
) {
    val light = theme.light(isSystemInDarkTheme())
    val palette = if (light) ChunksLightPalette else ChunksDarkPalette
    if (window != null) {
        // The app surface extends behind system bars; apply the same palette to the window.
        DisposableEffect(window, palette) {
            val bars = WindowCompat.getInsetsController(window, window.decorView)
            bars.isAppearanceLightStatusBars = light
            bars.isAppearanceLightNavigationBars = light
            window.setBackgroundDrawable(ColorDrawable(palette.background.toArgb()))
            onDispose { }
        }
    }
    // Applied before any child reads a token, so one frame never mixes two palettes.
    if (ChunksColors.palette !== palette) ChunksColors.palette = palette
    val accent = ColourRole.ACCENT.color
    MaterialTheme(colorScheme = remember(palette, accent) { chunksColorScheme(palette, accent) }, typography = ChunksTypography,
        shapes = ChunksShapes) {
        val language = ActiveLanguage.current
        // Built-in English follows the direction of the device, as before. A chosen language brings its own.
        val direction = if (language == null) LocalLayoutDirection.current else if (language.rightToLeft) LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(LocalLayoutDirection provides direction) { ProvideEnvironmentAppearance(content) }
    }
}
