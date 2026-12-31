package io.github.gamesbyian.chunks

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.MainThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Theme and colour edits share a file and one reviewed commit boundary. */
internal object AppearancePreferences {
    private val edits = Mutex()
    private var initializedFor: Context? = null

    fun preferences(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("app-appearance", Context.MODE_PRIVATE)

    @MainThread
    fun initialize(context: Context) {
        val application = context.applicationContext
        if (initializedFor === application) return
        AppThemePreference.load(application)
        ColourChoices.load(application)
        InterfaceDisplay.load(application)
        initializedFor = application
    }

    suspend fun commit(
        context: Context,
        reviewed: () -> Boolean,
        edit: SharedPreferences.Editor.() -> Unit,
        apply: () -> Unit
    ): Boolean = edits.withLock {
        coroutineContext.ensureActive()
        if (!reviewed()) return@withLock false
        // After admission, keep the disk result and live presentation together even if the editor leaves.
        withContext(NonCancellable) {
            val saved = withContext(Dispatchers.IO) {
                try { preferences(context).edit().apply(edit).commit() }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: RuntimeException) { false }
            }
            if (saved) apply()
            saved
        }
    }
}
