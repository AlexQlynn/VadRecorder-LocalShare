package com.vadrecorder.app.util

import java.util.Locale

object FormatUtil {

    fun duration(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        return String.format(
            Locale.US, "%02d:%02d:%02d",
            total / 3600, (total % 3600) / 60, total % 60
        )
    }

    fun size(bytes: Long): String {
        val b = bytes.coerceAtLeast(0).toDouble()
        return when {
            b < 1024 -> "${bytes}B"
            b < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", b / 1024)
            b < 1024 * 1024 * 1024 -> String.format(Locale.US, "%.2f MB", b / (1024 * 1024))
            else -> String.format(Locale.US, "%.2f GB", b / (1024 * 1024 * 1024))
        }
    }
}
