package com.kofu.assistant.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.kofu.assistant.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val title: String,
    val body: String,
    val apkDownloadUrl: String?,
    val releasePageUrl: String,
    val isNewer: Boolean
)

sealed class UpdateCheckResult {
    data object Idle : UpdateCheckResult()
    data object Loading : UpdateCheckResult()
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestTag: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    val CURRENT_VERSION_NAME: String get() = BuildConfig.VERSION_NAME
    val CURRENT_VERSION_TAG: String get() = BuildConfig.VERSION_NAME
    private const val GITHUB_RELEASES_URL = "https://api.github.com/repos/Kineyo/Kofu_Mobile/releases"
    private const val GITHUB_RELEASES_PAGE = "https://github.com/Kineyo/Kofu_Mobile/releases"
    private const val NORI_ASSET_PREFIX = "nori-"
    private val SEMVER_REGEX = Regex("""(\d+(?:\.\d+)*)""")

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun checkLatestRelease(currentVersion: String = CURRENT_VERSION_NAME): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(GITHUB_RELEASES_URL)
                .header("Accept", "application/vnd.github.v3+json")
                .header("User-Agent", "Experimento-Nori-App")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${response.code}: No se pudo consultar GitHub Releases de Experimento Nori"))
                }

                val body = response.body?.string() ?: return@withContext Result.failure(Exception("Respuesta vacía de GitHub"))
                val releasesArray = JSONArray(body)
                if (releasesArray.length() == 0) {
                    return@withContext Result.failure(Exception("No se encontraron releases de Experimento Nori publicadas aún"))
                }

                val siliconTier = BuildConfig.SILICON_TIER
                var selectedRelease: JSONObject? = null
                var selectedApkUrl: String? = null

                for (rIdx in 0 until releasesArray.length()) {
                    val candidate = releasesArray.getJSONObject(rIdx)
                    if (candidate.optBoolean("draft", false)) continue

                    val candidateTag = candidate.optString("tag_name", "").trim()
                    val assetsArray = candidate.optJSONArray("assets") ?: JSONArray()
                    val assets = buildList {
                        for (i in 0 until assetsArray.length()) {
                            val asset = assetsArray.getJSONObject(i)
                            val name = asset.optString("name", "")
                            val url = asset.optString("browser_download_url", "")
                            if (name.isNotBlank() && url.isNotBlank()) {
                                add(name to url)
                            }
                        }
                    }

                    val matchedApk = selectMatchingApkUrl(assets, siliconTier)
                    val isNoriTag = candidateTag.startsWith(NORI_ASSET_PREFIX, ignoreCase = true) ||
                        candidateTag.contains("nori", ignoreCase = true)

                    if (matchedApk != null || isNoriTag) {
                        selectedRelease = candidate
                        selectedApkUrl = matchedApk
                        break
                    }
                }

                val latestObj = selectedRelease
                    ?: return@withContext Result.failure(
                        Exception("No hay releases compatibles con Experimento Nori ($siliconTier)")
                    )

                val tagName = latestObj.optString("tag_name", "").trim()
                val title = latestObj.optString("name", "Experimento Nori $tagName")
                val releaseBody = latestObj.optString("body", "")
                val htmlUrl = latestObj.optString("html_url", GITHUB_RELEASES_PAGE)

                val isNewer = isTagNewer(tagName, currentVersion)
                Result.success(
                    ReleaseInfo(
                        tagName = tagName,
                        title = title,
                        body = releaseBody,
                        apkDownloadUrl = selectedApkUrl ?: htmlUrl,
                        releasePageUrl = htmlUrl,
                        isNewer = isNewer
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error comprobando actualizaciones de Experimento Nori", e)
            Result.failure(e)
        }
    }

    /**
     * Selecciona un APK release perteneciente a Experimento Nori (`nori-*`):
     * prioriza coincidencias por nivel de silicio y hace fallback al APK universal ARM64.
     */
    fun selectMatchingApkUrl(
        assets: List<Pair<String, String>>,
        siliconTier: String = BuildConfig.SILICON_TIER
    ): String? {
        val tierToken = tierKeywordFor(siliconTier)
        val tierMatched = assets.firstOrNull { (name, _) ->
            val lower = name.lowercase()
            lower.startsWith(NORI_ASSET_PREFIX) &&
                lower.endsWith(".apk") &&
                !lower.contains("debug") &&
                (lower.contains("-$tierToken-") || lower.contains("_${tierToken}_") || lower.contains("-$tierToken."))
        }?.second
        if (tierMatched != null) return tierMatched

        return assets.firstOrNull { (name, _) ->
            val lower = name.lowercase()
            lower.startsWith(NORI_ASSET_PREFIX) &&
                lower.endsWith(".apk") &&
                !lower.contains("debug") &&
                (lower.contains("universal") ||
                    (!lower.contains("-7nm-") && !lower.contains("-5nm-") && !lower.contains("-frontier-")))
        }?.second
    }

    fun tierKeywordFor(siliconTier: String): String = when (siliconTier.uppercase()) {
        "7NM_LEGACY" -> "7nm"
        "FRONTIER_SUB5NM" -> "frontier"
        else -> "5nm"
    }

    fun isTagNewer(latestTag: String, currentVersion: String): Boolean {
        val latestParts = extractVersionParts(latestTag)
        val currentParts = extractVersionParts(currentVersion)

        val maxLen = maxOf(latestParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val l = latestParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }

    private fun extractVersionParts(raw: String): List<Int> {
        val stripped = raw.trim()
            .removePrefix("nori-")
            .removePrefix("NORI-")
            .removePrefix("v")
            .removePrefix("V")
        val match = SEMVER_REGEX.find(stripped)?.groupValues?.getOrNull(1) ?: return emptyList()
        return match.split(".").mapNotNull { it.toIntOrNull() }
    }

    fun openDownload(context: Context, downloadUrl: String) {
        val uri = Uri.parse(downloadUrl)
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()

        if (scheme != "https" || host == null || (!host.endsWith("github.com") && !host.endsWith("githubusercontent.com"))) {
            Log.e(TAG, "Rechazada URL no confiable o no segura para actualización: $downloadUrl")
            return
        }

        try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Error abriendo URL de actualización: $downloadUrl", e)
        }
    }
}
