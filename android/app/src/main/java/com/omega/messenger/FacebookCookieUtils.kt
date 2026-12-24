package com.omega.messenger

import android.content.Context
import android.webkit.CookieManager

/** Merge persisted FCA cookies with same-account WebView cookies for Messenger E2EE. */
object FacebookCookieUtils {
    fun buildE2EECookieHeader(context: Context, cookieHeader: String, userId: String): String {
        fun parse(header: String): LinkedHashMap<String, String> {
            val values = linkedMapOf<String, String>()
            header.split(";").forEach { raw ->
                val pair = raw.trim()
                val separator = pair.indexOf('=')
                if (separator <= 0) return@forEach
                val name = pair.substring(0, separator).trim()
                if (name.isNotBlank()) values[name] = pair.substring(separator + 1).trim()
            }
            return values
        }
        val merged = parse(cookieHeader)
        val browser = linkedMapOf<String, String>()
        val manager = CookieManager.getInstance()
        parse(manager.getCookie("https://www.facebook.com").orEmpty()).forEach { (key, value) -> browser[key] = value }
        parse(manager.getCookie("https://web.facebook.com").orEmpty()).forEach { (key, value) -> browser[key] = value }
        if (browser["c_user"] == userId) merged.putAll(browser)
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}
