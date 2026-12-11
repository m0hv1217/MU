package com.example.visualrecorder.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.SecureRandom

data class LocalNodeIdentity(
    val id: String,
    val name: String
)

private val Context.nodeIdentityDataStore: DataStore<Preferences> by preferencesDataStore(name = "node_identity")

/**
 * 本机节点身份。node_id 只在本应用首次需要时生成一次，并写入独立 DataStore；
 * 不读取 IMEI、MAC、序列号等任何硬件标识。卸载重装后 DataStore 被清空，才会生成新 id。
 */
class NodeIdentityStore(private val context: Context) {

    private val appContext = context.applicationContext

    suspend fun getOrCreate(fallbackName: String): LocalNodeIdentity = mutex.withLock {
        val prefs = appContext.nodeIdentityDataStore.data.catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }.first()

        val storedId = prefs[Keys.NODE_ID]?.trim().orEmpty()
        val id = if (isValidNodeId(storedId)) {
            storedId
        } else {
            generateNodeId().also { generated ->
                appContext.nodeIdentityDataStore.edit { it[Keys.NODE_ID] = generated }
            }
        }
        val storedName = prefs[Keys.NODE_NAME]?.trim().orEmpty()
        val name = storedName.ifBlank { fallbackName.trim() }.ifBlank { DEFAULT_NODE_NAME }
        return LocalNodeIdentity(id = id, name = name)
    }

    /** 预留的可选节点名写入入口；当前版本默认使用 Build.MODEL。 */
    suspend fun setNodeName(name: String) {
        appContext.nodeIdentityDataStore.edit { prefs ->
            val clean = name.trim().take(MAX_NODE_NAME_LENGTH)
            if (clean.isEmpty()) prefs.remove(Keys.NODE_NAME) else prefs[Keys.NODE_NAME] = clean
        }
    }

    private fun generateNodeId(): String {
        val chars = CharArray(NODE_ID_LENGTH)
        repeat(NODE_ID_LENGTH) {
            chars[it] = NODE_ID_ALPHABET[random.nextInt(NODE_ID_ALPHABET.length)]
        }
        return String(chars)
    }

    private fun isValidNodeId(value: String): Boolean =
        value.length == NODE_ID_LENGTH && value.all { it in NODE_ID_ALPHABET }

    private object Keys {
        val NODE_ID = stringPreferencesKey("node_id")
        val NODE_NAME = stringPreferencesKey("node_name")
    }

    private companion object {
        const val NODE_ID_LENGTH = 16
        const val MAX_NODE_NAME_LENGTH = 64
        const val DEFAULT_NODE_NAME = "目-MU 节点"
        const val NODE_ID_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
        val random = SecureRandom()
        val mutex = Mutex()
    }
}
