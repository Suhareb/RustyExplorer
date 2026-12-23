package com.suhareb.rustyexplorer.core.storage

private val RESTRICTED = Regex("(^|/)Android/(data|obb)(/|$)")

/**
 * True for Android/data and Android/obb (and anything inside them) on any volume. Normal apps
 * cannot list or modify these on Android 11+, so they are handled through Shizuku when available.
 * Other apps' private /data/data directories are deliberately NOT treated as reachable.
 */
fun isRestrictedPath(path: String): Boolean = RESTRICTED.containsMatchIn(path)
