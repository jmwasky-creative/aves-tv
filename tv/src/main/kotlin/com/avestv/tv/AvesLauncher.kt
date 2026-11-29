package com.avestv.tv

import android.content.Context
import android.content.Intent
import android.os.Environment
import com.avestv.protocol.DebugLogStore
import com.avestv.protocol.DiscoveryProtocol
import java.io.File

object AvesLauncher {

    const val EXTRA_KEY_PAGE = "page"
    const val EXTRA_KEY_FILTERS_ARRAY = "filters"
    const val PAGE_COLLECTION = "/collection"

    val CANDIDATE_PACKAGES = listOf(
        "deckers.thibault.aves",
        "deckers.thibault.aves.libre",
        "deckers.thibault.aves.izzy",
        "deckers.thibault.aves.huawei",
        "deckers.thibault.aves.debug",
    )

    const val NOT_INSTALLED_MESSAGE = "电视上尚未安装原版 Aves 相册，请从 F-Droid 或 GitHub 安装 Aves 后再打开"

    sealed class LaunchResult {
        data class Launched(
            val packageName: String,
            val usedLeanback: Boolean,
            val targetAlbumPath: String? = null,
        ) : LaunchResult()

        data class NotInstalled(val message: String) : LaunchResult()
        data class Failed(val packageName: String, val message: String, val cause: Throwable) : LaunchResult()
    }

    fun normalizeAlbumPath(rawPath: String): String = rawPath.trim().trimEnd('/', '\\')

    fun buildAlbumFilterJson(albumDirPath: String): String {
        val normalized = normalizeAlbumPath(albumDirPath)
        val escaped = buildString(normalized.length + 8) {
            for (ch in normalized) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
        return """{"type":"album","album":"$escaped"}"""
    }

    @Suppress("DEPRECATION")
    fun resolveAlbumDirectory(albumName: String): String {
        val safeAlbum = DiscoveryProtocol.sanitizeAlbumName(albumName)
        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        return normalizeAlbumPath(File(picturesDir, "TVAlbums/$safeAlbum").absolutePath)
    }

    fun <T> launch(
        candidates: List<String> = CANDIDATE_PACKAGES,
        targetAlbumPath: String? = null,
        resolveLaunchIntent: (String) -> T?,
        resolveLeanbackIntent: (String) -> T?,
        start: (T) -> Unit,
    ): LaunchResult {
        val normalizedTarget = targetAlbumPath?.let(::normalizeAlbumPath)?.takeIf { it.isNotEmpty() }
        for (pkg in candidates) {
            val normal = resolveLaunchIntent(pkg)
            val intent = normal ?: resolveLeanbackIntent(pkg)
            if (intent != null) {
                val usedLeanback = normal == null
                return try {
                    start(intent)
                    LaunchResult.Launched(pkg, usedLeanback, normalizedTarget)
                } catch (e: Throwable) {
                    LaunchResult.Failed(
                        packageName = pkg,
                        message = "打开 Aves 失败：${e.message ?: e.javaClass.simpleName}",
                        cause = e,
                    )
                }
            }
        }
        return LaunchResult.NotInstalled(NOT_INSTALLED_MESSAGE)
    }

    fun open(
        context: Context,
        albumDirPath: String? = null,
        logStore: DebugLogStore? = null,
    ): LaunchResult {
        val pm = context.packageManager
        val targetPath = albumDirPath?.let(::normalizeAlbumPath)?.takeIf { it.isNotEmpty() }
        val result = launch(
            targetAlbumPath = targetPath,
            resolveLaunchIntent = { pkg -> pm.getLaunchIntentForPackage(pkg) },
            resolveLeanbackIntent = { pkg -> pm.getLeanbackLaunchIntentForPackage(pkg) },
            start = { intent ->
                if (targetPath != null) {
                    intent.action = Intent.ACTION_MAIN
                    intent.putExtra(EXTRA_KEY_PAGE, PAGE_COLLECTION)
                    intent.putExtra(EXTRA_KEY_FILTERS_ARRAY, arrayOf(buildAlbumFilterJson(targetPath)))
                    intent.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                } else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            },
        )
        when (result) {
            is LaunchResult.Launched ->
                logStore?.info(
                    "AVES",
                    "Launched ${result.packageName} (leanback=${result.usedLeanback}, album=${result.targetAlbumPath ?: "home"})",
                )
            is LaunchResult.NotInstalled ->
                logStore?.warn("AVES", "Aves not installed; checked ${CANDIDATE_PACKAGES.joinToString(",")}")
            is LaunchResult.Failed ->
                logStore?.error("AVES", "Failed to launch ${result.packageName}", result.cause)
        }
        return result
    }
}
