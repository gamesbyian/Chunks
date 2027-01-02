package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences

/**
 * Android's real interrupted commit: readers in this process see the new values, `commit()` says false and the file
 * keeps the old ones. [restart] is what the next process would read.
 */
internal class InterruptedPreferences(base: Context) : ContextWrapper(base) {
    var failing = false
    private val open = HashMap<String, Saved>()
    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        open.getOrPut(name) { Saved(super.getSharedPreferences(name, mode)) }

    fun restart(): InterruptedPreferences {
        open.values.forEach { it.onDisk?.let { old -> it.rewrite(old) } }
        return InterruptedPreferences(baseContext)
    }

    private inner class Saved(val real: SharedPreferences) : SharedPreferences by real {
        var onDisk: Map<String, Any?>? = null
        override fun edit(): SharedPreferences.Editor = Edit(real.edit())
        fun rewrite(values: Map<String, Any?>) {
            val editor = real.edit().clear()
            for ((key, value) in values) when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.map { it as String }.toSet())
                else -> error("unused type")
            }
            check(editor.commit())
        }

        private inner class Edit(val to: SharedPreferences.Editor) : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = apply { to.putString(key, value) }
            override fun putStringSet(key: String?, values: Set<String>?) = apply { to.putStringSet(key, values) }
            override fun putInt(key: String?, value: Int) = apply { to.putInt(key, value) }
            override fun putLong(key: String?, value: Long) = apply { to.putLong(key, value) }
            override fun putFloat(key: String?, value: Float) = apply { to.putFloat(key, value) }
            override fun putBoolean(key: String?, value: Boolean) = apply { to.putBoolean(key, value) }
            override fun remove(key: String?) = apply { to.remove(key) }
            override fun clear() = apply { to.clear() }
            override fun apply() { commit() }
            override fun commit(): Boolean {
                if (failing && onDisk == null) onDisk = real.all.toMap()
                if (!failing) onDisk = null
                return to.commit() && !failing
            }
        }
    }
}
