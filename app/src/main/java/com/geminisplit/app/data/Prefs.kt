package com.geminisplit.app.data

import android.content.Context
import android.content.SharedPreferences

class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("geminisplit_prefs", Context.MODE_PRIVATE)

    var splitRatio: Float
        get() = sp.getFloat(KEY_SPLIT_RATIO, 0.50f).coerceIn(0.25f, 0.75f)
        set(value) = sp.edit().putFloat(KEY_SPLIT_RATIO, value.coerceIn(0.25f, 0.75f)).apply()

    fun getDpiScale(paneKey: String): Float =
        sp.getFloat("dpi_scale_$paneKey", sp.getFloat(KEY_LEGACY_DPI_SCALE, 0.85f))
            .coerceIn(0.55f, 1.35f)

    fun setDpiScale(paneKey: String, value: Float) {
        sp.edit().putFloat("dpi_scale_$paneKey", value.coerceIn(0.55f, 1.35f)).apply()
    }

    fun getLastAppPackage(paneKey: String): String? =
        sp.getString("last_pkg_$paneKey", null)

    fun getLastAppActivity(paneKey: String): String? =
        sp.getString("last_act_$paneKey", null)

    fun setLastApp(paneKey: String, pkg: String?, act: String?) {
        sp.edit()
            .putString("last_pkg_$paneKey", pkg)
            .putString("last_act_$paneKey", act)
            .apply()
    }

    fun getPinnedPackages(): Set<String> =
        sp.getStringSet(KEY_PINNED, emptySet())?.toSet() ?: emptySet()

    fun togglePinned(pkg: String): Boolean {
        val set = getPinnedPackages().toMutableSet()
        val nowPinned = if (set.contains(pkg)) {
            set.remove(pkg)
            false
        } else {
            set.add(pkg)
            true
        }
        sp.edit().putStringSet(KEY_PINNED, set).apply()
        return nowPinned
    }

    fun getRecentPackages(): List<String> {
        val raw = sp.getString(KEY_RECENTS, "") ?: ""
        return if (raw.isBlank()) emptyList() else raw.split(",").filter { it.isNotBlank() }
    }

    fun pushRecent(pkg: String) {
        val list = getRecentPackages().toMutableList()
        list.remove(pkg)
        list.add(0, pkg)
        val trimmed = list.take(12)
        sp.edit().putString(KEY_RECENTS, trimmed.joinToString(",")).apply()
    }

    companion object {
        private const val KEY_SPLIT_RATIO = "split_ratio"
        private const val KEY_LEGACY_DPI_SCALE = "dpi_scale"
        private const val KEY_PINNED = "pinned_pkgs"
        private const val KEY_RECENTS = "recent_pkgs"
    }
}
