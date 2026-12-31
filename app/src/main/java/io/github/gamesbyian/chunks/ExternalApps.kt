package io.github.gamesbyian.chunks

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The icons of other apps that Chunks offers a file to. Each comes from the installed app itself, never from a list in
 * Chunks or from the internet, and only for an app that already answered a query for one kind of file.
 */
internal object AppIcons {
    private const val MIN_ENTRY_BYTES = 64 * 1024
    private const val MAX_CACHE_BYTES = 24 * MIN_ENTRY_BYTES
    private val kept = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        // Keep at most 24 entries, with fewer when larger icons use more memory.
        override fun sizeOf(key: String, value: Bitmap) = maxOf(MIN_ENTRY_BYTES, value.allocationByteCount)
    }

    /** Off main. Null when the app is gone or has no usable icon. An updated app is read again. */
    fun read(context: Context, app: ComponentName, px: Int): Bitmap? = try {
        val packages = context.packageManager
        val key = "${app.flattenToString()} ${packages.getPackageInfo(app.packageName, 0).lastUpdateTime} $px"
        kept.get(key) ?: draw(packages.getActivityIcon(app), px)?.also { kept.put(key, it) }
    } catch (_: Exception) { null }

    /**
     * [icon] in a full square, for Chunks to put its own outline round. The two layers of an adaptive icon keep the size
     * and place that Android gives them, so what an outline cuts off is only what every launcher may cut off. Any
     * other icon is shown whole, in its own proportions, with room between it and the outline.
     */
    fun draw(icon: Drawable, px: Int): Bitmap? {
        if (px !in 1..512) return null
        val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        if (icon is AdaptiveIconDrawable) {
            // The visible 72 of a layer's 108 units.
            val beyond = px / 4
            listOfNotNull(icon.background, icon.foreground).forEach {
                it.setBounds(-beyond, -beyond, px + beyond, px + beyond)
                it.draw(canvas)
            }
            return bitmap
        }
        val room = px * 3 / 4
        val width = icon.intrinsicWidth.takeIf { it > 0 } ?: 1
        val height = icon.intrinsicHeight.takeIf { it > 0 } ?: 1
        val scale = room.toFloat() / maxOf(width, height)
        val across = (width * scale).roundToInt().coerceAtLeast(1)
        val down = (height * scale).roundToInt().coerceAtLeast(1)
        icon.setBounds((px - across) / 2, (px - down) / 2, (px + across) / 2, (px + down) / 2)
        icon.draw(canvas)
        return bitmap
    }

    /** One app has one outline, whichever of its screens opens a file and whenever it is shown. */
    fun outline(app: ComponentName) = MouldedShape("app\u0000" + app.packageName, ChunksMoulds.App)
}

/** [app]'s own icon in its Chunks outline. Its name always stands beside it, so it is not read aloud. */
@Composable
internal fun AppMark(app: ComponentName, size: Dp = 40.dp, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val px = with(LocalDensity.current) { size.roundToPx() }
    val icon = key(context, app, px) {
        produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.IO) { AppIcons.read(context, app, px)?.asImageBitmap() }
        }.value
    }
    val outline = remember(app.packageName) { AppIcons.outline(app) }
    Box(modifier.size(size).clip(outline).background(ChunksColors.Muted).border(1.dp, ChunksColors.Outline, outline)
        .testTag("app-mark"), contentAlignment = Alignment.Center) {
        if (icon == null) ChunksGlyph(R.drawable.chunks_glyph_browse_file, size * .55f, tint = ChunksColors.TextSecondary)
        else Image(icon, contentDescription = null, modifier = Modifier.fillMaxSize())
    }
}
