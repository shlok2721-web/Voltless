package com.voltless.companion.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class HotspotMethod(val id: String) {
    AUTO("auto"), SHIZUKU("shizuku"), LOCAL_ONLY("local");
    companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } ?: AUTO }
}

data class HistoryItem(val time: Long, val send: Boolean, val name: String, val size: Long, val ok: Boolean, val message: String)

/** Small AES-GCM wrapper around an Android Keystore key, used for the optional manual hotspot password. */
private object SecretBox {
    private const val ALIAS = "voltless_prefs_key"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build()
        )
        return g.generateKey()
    }

    fun seal(text: String): String {
        if (text.isEmpty()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val ct = c.doFinal(text.toByteArray())
        return Base64.encodeToString(c.iv + ct, Base64.NO_WRAP)
    }

    fun open(blob: String?): String {
        if (blob.isNullOrEmpty()) return ""
        return try {
            val raw = Base64.decode(blob, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            String(c.doFinal(raw, 12, raw.size - 12))
        } catch (_: Exception) { "" }
    }
}

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("voltless", Context.MODE_PRIVATE)

    val deviceAddress = MutableStateFlow(sp.getString("dev_addr", null))
    val deviceName = MutableStateFlow(sp.getString("dev_name", null))
    val listening = MutableStateFlow(sp.getBoolean("listening", true))
    val autoAccept = MutableStateFlow(sp.getBoolean("auto_accept", false))
    val saveTree = MutableStateFlow(sp.getString("save_tree", null))
    val hotspotMethod = MutableStateFlow(HotspotMethod.of(sp.getString("hs_method", null)))
    val reuseWifi = MutableStateFlow(sp.getBoolean("reuse_wifi", true))
    val manualSsid = MutableStateFlow(sp.getString("man_ssid", "") ?: "")
    val manualPass = MutableStateFlow(SecretBox.open(sp.getString("man_pass", null)))
    val history = MutableStateFlow(loadHistory())

    fun registerDevice(address: String, name: String) {
        sp.edit().putString("dev_addr", address).putString("dev_name", name).apply()
        deviceAddress.value = address; deviceName.value = name
    }

    fun forgetDevice() {
        sp.edit().remove("dev_addr").remove("dev_name").apply()
        deviceAddress.value = null; deviceName.value = null
    }

    fun setListening(v: Boolean) { sp.edit().putBoolean("listening", v).apply(); listening.value = v }
    fun setAutoAccept(v: Boolean) { sp.edit().putBoolean("auto_accept", v).apply(); autoAccept.value = v }
    fun setSaveTree(uri: String?) { sp.edit().putString("save_tree", uri).apply(); saveTree.value = uri }
    fun setHotspotMethod(m: HotspotMethod) { sp.edit().putString("hs_method", m.id).apply(); hotspotMethod.value = m }
    fun setReuseWifi(v: Boolean) { sp.edit().putBoolean("reuse_wifi", v).apply(); reuseWifi.value = v }

    fun setManualCredentials(ssid: String, pass: String) {
        sp.edit().putString("man_ssid", ssid).putString("man_pass", SecretBox.seal(pass)).apply()
        manualSsid.value = ssid; manualPass.value = pass
    }

    fun addHistory(item: HistoryItem) {
        val list = (listOf(item) + history.value).take(20)
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("t", it.time).put("s", it.send).put("n", it.name)
                .put("z", it.size).put("ok", it.ok).put("m", it.message))
        }
        sp.edit().putString("history", arr.toString()).apply()
        history.value = list
    }

    fun clearHistory() { sp.edit().remove("history").apply(); history.value = emptyList() }

    private fun loadHistory(): List<HistoryItem> = try {
        val arr = JSONArray(sp.getString("history", "[]"))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            HistoryItem(o.getLong("t"), o.getBoolean("s"), o.getString("n"), o.getLong("z"), o.getBoolean("ok"), o.getString("m"))
        }
    } catch (_: Exception) { emptyList() }
}
