package com.voltless.priv.shizuku

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Remembers which uids the user allowed / denied "for good". Lives in a plain file because the
 * server process has no app sandbox; one file per server uid so a root server and a shell server
 * never fight over file ownership. Flag values match upstream Shizuku's ConfigManager.
 */
class ShizukuConfig(private val file: File) {
    companion object {
        const val FLAG_ALLOWED = 1 shl 1
        const val FLAG_DENIED = 1 shl 2
        const val MASK_PERMISSION = FLAG_ALLOWED or FLAG_DENIED
    }

    private val flags = HashMap<Int, Int>()
    private val packages = HashMap<Int, MutableSet<String>>()

    init {
        load()
    }

    @Synchronized
    fun get(uid: Int): Int = flags[uid] ?: 0

    @Synchronized
    fun packagesOf(uid: Int): Set<String> = packages[uid]?.toSet() ?: emptySet()

    @Synchronized
    fun uids(): Set<Int> = flags.keys.toSet()

    @Synchronized
    fun update(uid: Int, pkgs: Collection<String>?, mask: Int, value: Int) {
        val old = flags[uid] ?: 0
        val new = (old and mask.inv()) or (value and mask)
        if (new == 0) {
            flags.remove(uid)
            packages.remove(uid)
        } else {
            flags[uid] = new
            if (pkgs != null) packages.getOrPut(uid) { HashSet() }.addAll(pkgs)
        }
        save()
    }

    private fun load() {
        try {
            if (!file.exists()) return
            val arr = JSONObject(file.readText()).getJSONArray("entries")
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                val uid = e.getInt("uid")
                flags[uid] = e.getInt("flags")
                val set = HashSet<String>()
                val p = e.optJSONArray("packages")
                if (p != null) for (j in 0 until p.length()) set.add(p.getString(j))
                packages[uid] = set
            }
        } catch (_: Throwable) {
            flags.clear()
            packages.clear()
        }
    }

    private fun save() {
        try {
            val arr = JSONArray()
            for ((uid, f) in flags) {
                arr.put(
                    JSONObject().put("uid", uid).put("flags", f)
                        .put("packages", JSONArray(packages[uid]?.toList() ?: emptyList<String>()))
                )
            }
            val tmp = File(file.path + ".tmp")
            tmp.writeText(JSONObject().put("entries", arr).toString())
            tmp.setReadable(false, false); tmp.setReadable(true, true)
            tmp.setWritable(false, false); tmp.setWritable(true, true)
            tmp.renameTo(file)
        } catch (_: Throwable) {
            // Not fatal: the choice then only lasts until the server restarts.
        }
    }
}
