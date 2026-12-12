package com.lofipod.app.util

import android.content.Context

/**
 * The installed versionName, read from the package manager rather than
 * BuildConfig: `buildConfig` is off in this module (AGP 8 default) and the
 * release workflow injects versionName through a gradle property, which the
 * package metadata always reflects. Only used in User-Agent strings, so a
 * failed lookup falls back to "0.x" instead of breaking a request.
 *
 * Promoted from the downloader's private helper so the player's HTTP
 * factory sends the same `LofiPod/<version>` UA as downloads do.
 */
object AppVersion {
    @Volatile private var cached: String? = null

    fun label(context: Context): String = cached ?: runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.x"
    }.getOrElse { "0.x" }.also { cached = it }

    /** `LofiPod/<versionName>`. */
    fun userAgent(context: Context): String = "LofiPod/${label(context)}"
}
