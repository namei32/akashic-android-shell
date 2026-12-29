package com.akashic.shell

import org.json.JSONArray
import org.json.JSONException

object ServerListHelper {
    fun parse(raw: String?, fallback: String?): List<String> {
        val result = mutableListOf<String>()
        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i, "").trim()
                    if (item.isNotEmpty() && item !in result) result.add(item)
                }
            } catch (_: JSONException) {
            }
        }
        val fb = fallback?.trim().orEmpty()
        if (fb.isNotEmpty() && fb !in result) result.add(fb)
        return result
    }

    fun add(list: List<String>, url: String): List<String> {
        val clean = url.trim()
        if (clean.isEmpty() || clean in list) return list
        return list + clean
    }

    fun remove(list: List<String>, url: String): List<String> {
        val clean = url.trim()
        return list.filterNot { it == clean }
    }

    fun serialize(list: List<String>): String = JSONArray(list).toString()
}
