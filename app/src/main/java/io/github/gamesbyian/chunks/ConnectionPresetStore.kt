package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.rpc.ClientConnectionPreset
import io.github.gamesbyian.chunks.rpc.ClientNetworkEditor
import io.github.gamesbyian.chunks.rpc.NetworkField
import io.github.gamesbyian.chunks.rpc.NetworkTarget
import io.github.gamesbyian.chunks.rpc.PresetValues
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * O042: a saved client's peer and upload-slot limits from before its last connection preset, so Go back is still offered
 * after Chunks closes. Only the numbers and the client's opaque key are kept; Go back is reviewed against a fresh read.
 */
internal class ConnectionPresetStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_connection_presets_v1", Context.MODE_PRIVATE)

    fun read(key: String): PresetValues? = synchronized(LOCK) { rows().firstOrNull { it.first == key }?.second }

    /** Null values forget the client's entry. [wait] returns only once the change is on disk. */
    fun write(key: String, values: PresetValues?, wait: Boolean = true): Boolean = synchronized(LOCK) {
        val next = (rows().filterNot { it.first == key } + listOfNotNull(values?.takeIf { it.isNotEmpty() }?.let { key to it })).takeLast(MAX)
        val array = JSONArray()
        next.forEach { (client, limits) ->
            array.put(JSONObject().put("client", client).put("limits", JSONObject().apply {
                limits.forEach { (field, target) -> put(field.name, (target as? NetworkTarget.Count)?.count ?: JSONObject.NULL) }
            }))
        }
        val edit = prefs.edit().putString(K_ROWS, array.toString())
        if (wait) edit.commit() else { edit.apply(); true }
    }

    /** An unusable record offers nothing to go back to. */
    private fun rows(): List<Pair<String, PresetValues>> = try {
        val array = JSONArray(prefs.getString(K_ROWS, null) ?: "[]")
        List(array.length()) { index ->
            val row = array.getJSONObject(index)
            val limits = row.getJSONObject("limits")
            row.getString("client") to limits.keys().asSequence().associate { name ->
                val field = NetworkField.valueOf(name)
                require(field in ClientConnectionPreset.ORDER)
                field to if (limits.isNull(name)) NetworkTarget.Unlimited
                    else NetworkTarget.Count(limits.getLong(name).also { require(it in 0..ClientNetworkEditor.MAX_PEERS) })
            }
        }
    } catch (_: Exception) { emptyList() }

    private companion object {
        val LOCK = Any()
        const val K_ROWS = "rows"
        const val MAX = 48
    }
}

/** Null until the roster shows this exact rTorrent address and account as saved. */
@Composable
internal fun savedRTorrentPresetKey(id: String): String? {
    val app = LocalContext.current.applicationContext
    val key by produceState<String?>(null, app, id) {
        value = withContext(Dispatchers.IO) { RTorrentStallClient.saved(app, id) }?.let { "rtorrent:" + it.profileId }
    }
    return key
}
