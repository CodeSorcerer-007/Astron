package com.astron.app.core.util

import android.util.Log
import com.astron.app.BuildConfig

/**
 * Structured logging helper that suppresses debug chatter in release builds
 * and redacts sensitive tokens, passphrases, and full filesystem paths.
 */
object AstronLog {

    fun d(tag: String, message: String) {
        if (BuildConfig.DEBUG) {
            Log.d(tag, message)
        }
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null && BuildConfig.DEBUG) {
            Log.w(tag, message, throwable)
        } else {
            Log.w(tag, message)
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e(tag, message, throwable)
        } else {
            Log.e(tag, message)
        }
    }

    fun redactSecret(secret: String?): String {
        if (secret.isNullOrBlank()) return "<empty>"
        return if (secret.length <= 4) "***" else "${secret.take(2)}***(${secret.length})"
    }

    fun redactHost(host: String?): String {
        if (host.isNullOrBlank()) return "<none>"
        val parts = host.split('.')
        return if (parts.size == 4 && parts.all { it.toIntOrNull() != null }) {
            "${parts[0]}.${parts[1]}.*.*"
        } else if (host.length > 6) {
            "${host.take(3)}***"
        } else {
            "***"
        }
    }
}
