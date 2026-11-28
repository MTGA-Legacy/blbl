package blbl.cat3399.core.update

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import blbl.cat3399.BuildConfig
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.net.await
import blbl.cat3399.core.net.bodyOrNull
import blbl.cat3399.core.net.evictConnectionPool
import blbl.cat3399.core.net.ipv4OnlyDns
import blbl.cat3399.core.net.statusCode
import blbl.cat3399.core.net.statusMessage
import blbl.cat3399.core.prefs.AppPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

object ApkUpdater {
    enum class UpdateChannel(
        val prefValue: String,
        val label: String,
    ) {
        FORMAL(AppPrefs.UPDATE_CHANNEL_FORMAL, "正式版"),
        TEST(AppPrefs.UPDATE_CHANNEL_TEST, "测试版"),
        ;

        companion object {
            fun fromPref(value: String?): UpdateChannel =
                if (value == TEST.prefValue) TEST else FORMAL
        }
    }

    private const val DEBUG_APK_URL = "https://cat3399.top/blbl/blbl-latest-debug.apk"
    private const val RELEASE_APK_URL = "https://cat3399.top/blbl/blbl-latest-release.apk"
    // This is a prerelease test build. Keep its explicit tag and asset name in sync with the
    // API19 release workflows; formal updates use versioned vX.Y.Z-api19 releases below.
    private const val API19_ROLLING_APK_URL =
        "https://github.com/MTGA-Legacy/blbl/releases/download/api19-latest/blbl-api19-kitkat-latest.apk"
    private const val API19_TEST_MANIFEST_URL =
        "https://github.com/MTGA-Legacy/blbl/releases/download/api19-latest/blbl-api19-kitkat-latest.json"
    private const val CHANGELOG_URL = "https://cat3399.top/blbl/CHANGELOG.md"
    private const val API19_CHANGELOG_URL = "https://raw.githubusercontent.com/MTGA-Legacy/blbl/mtga-api19-main/CHANGELOG.md"
    val TEST_APK_URL: String
        get() = if (isApi19Flavor) API19_ROLLING_APK_URL else if (BuildConfig.DEBUG) DEBUG_APK_URL else RELEASE_APK_URL
    val TEST_CHANGELOG_URL: String
        get() = if (isApi19Flavor) API19_CHANGELOG_URL else CHANGELOG_URL

    private const val COOLDOWN_MS = 5_000L

    @Volatile
    private var lastStartedAtMs: Long = 0L

    private val okHttpLazy: Lazy<OkHttpClient> =
        lazy {
            OkHttpClient.Builder()
                .dns(ipv4OnlyDns { BiliClient.prefs.ipv4OnlyEnabled })
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
        }

    private val okHttp: OkHttpClient
        get() = okHttpLazy.value

    fun evictConnections() {
        if (okHttpLazy.isInitialized()) okHttp.evictConnectionPool()
    }

    sealed class Progress {
        data object Connecting : Progress()

        data class Downloading(
            val downloadedBytes: Long,
            val totalBytes: Long?,
            val bytesPerSecond: Long,
        ) : Progress() {
            val percent: Int? =
                totalBytes?.takeIf { it > 0 }?.let { total ->
                    ((downloadedBytes.toDouble() / total.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
                }

            val hint: String =
                buildString {
                    if (totalBytes != null && totalBytes > 0) {
                        append("${formatBytes(downloadedBytes)} / ${formatBytes(totalBytes)}")
                    } else {
                        append(formatBytes(downloadedBytes))
                    }
                    if (bytesPerSecond > 0) append("（${formatBytes(bytesPerSecond)}/s）")
                }
        }
    }

    data class RemoteUpdate(
        val versionName: String,
        val changelog: String,
        val channel: UpdateChannel = UpdateChannel.FORMAL,
        val apkUrl: String? = null,
        val versionCode: Int? = null,
        val testBuildNumber: Int? = null,
        val commit: String? = null,
        val versions: List<RemoteUpdate> = emptyList(),
    ) {
        val displayVersionName: String
            get() =
                if (channel == UpdateChannel.TEST && testBuildNumber != null && !commit.isNullOrBlank()) {
                    "$versionName（测试构建 #$testBuildNumber · ${commit.take(7)}）"
                } else if (channel == UpdateChannel.TEST && testBuildNumber != null) {
                    "$versionName（测试构建 #$testBuildNumber）"
                } else if (channel == UpdateChannel.TEST) {
                    "$versionName（测试版）"
                } else {
                    versionName
                }

        val ignoreKey: String
            get() =
                if (channel == UpdateChannel.TEST && versionCode != null) {
                    "${channel.prefValue}:$versionCode"
                } else {
                    "${channel.prefValue}:$versionName"
                }

        val displayChangelog: String
            get() = changelog.ifBlank { "暂无更新日志" }
    }

    fun supportsTestChannel(): Boolean = isApi19Flavor

    fun currentChannel(): UpdateChannel {
        if (!supportsTestChannel()) return UpdateChannel.FORMAL
        return UpdateChannel.fromPref(BiliClient.prefs.updateChannel)
    }

    fun channelLabel(channel: UpdateChannel = currentChannel()): String = channel.label

    fun markStarted(nowMs: Long = System.currentTimeMillis()) {
        lastStartedAtMs = nowMs
    }

    fun cooldownLeftMs(nowMs: Long = System.currentTimeMillis()): Long {
        val last = lastStartedAtMs
        val left = (last + COOLDOWN_MS) - nowMs
        return left.coerceAtLeast(0)
    }

    suspend fun fetchLatestUpdate(channel: UpdateChannel = currentChannel()): RemoteUpdate {
        return withContext(Dispatchers.IO) {
            var lastError: Throwable? = null
            val maxAttempts = 3
            for (attempt in 1..maxAttempts) {
                ensureActive()
                try {
                    return@withContext when (channel) {
                        UpdateChannel.TEST -> fetchTestUpdateOnce()
                        UpdateChannel.FORMAL -> fetchLatestUpdateOnce(if (isApi19Flavor) API19_CHANGELOG_URL else CHANGELOG_URL)
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    lastError = t
                    val shouldRetry =
                        attempt < maxAttempts &&
                            (t is IOException || t.message?.startsWith("HTTP ") == true)
                    if (!shouldRetry) throw t
                    delay(400L * attempt)
                }
            }
            throw lastError ?: IllegalStateException("fetch latest version failed")
        }
    }

    private fun fetchLatestUpdateOnce(url: String): RemoteUpdate {
        val req =
            Request.Builder()
                .url(url)
                .header("Cache-Control", "no-cache")
                .get()
                .build()
        val call = okHttp.newCall(req)
        val res = call.execute()
        res.use { r ->
            check(r.isSuccessful) { "HTTP ${r.statusCode()} ${r.statusMessage()}" }
            val body = r.bodyOrNull() ?: error("empty body")
            return parseChangelog(body.string())
        }
    }

    private fun fetchTestUpdateOnce(): RemoteUpdate {
        val req =
            Request.Builder()
                // The rolling release reuses one asset name. A cache key prevents an
                // older CDN response from hiding a newly published test manifest.
                .url("$API19_TEST_MANIFEST_URL?t=${System.currentTimeMillis()}")
                .header("Cache-Control", "no-cache, no-store")
                .header("Pragma", "no-cache")
                .get()
                .build()
        val call = okHttp.newCall(req)
        val res = call.execute()
        res.use { r ->
            check(r.isSuccessful) { "HTTP ${r.statusCode()} ${r.statusMessage()}" }
            val body = r.bodyOrNull() ?: error("empty body")
            return parseTestManifest(body.string())
        }
    }

    internal fun parseChangelog(raw: String): RemoteUpdate {
        val versions = parseChangelogVersions(raw)
        return versions.first().copy(versions = versions)
    }

    internal fun parseTestManifest(raw: String): RemoteUpdate {
        val json = JSONObject(raw)
        check(json.optString("channel") == UpdateChannel.TEST.prefValue) { "测试更新清单通道无效" }
        val versionName = json.optString("version_name").trim()
        check(parseVersion(versionName) != null) { "测试更新版本号无效" }
        val versionCode = json.optLong("version_code", -1L).takeIf { it in 1..Int.MAX_VALUE }?.toInt()
        val buildNumber = json.optLong("build_number", -1L).takeIf { it in 1..Int.MAX_VALUE }?.toInt()
        val commit = json.optString("commit").trim().takeIf { it.isNotBlank() }
        val apkUrl = json.optString("apk_url").trim().takeIf { it.isNotBlank() } ?: API19_ROLLING_APK_URL
        return RemoteUpdate(
            versionName = versionName,
            changelog = json.optString("changelog").trim(),
            channel = UpdateChannel.TEST,
            apkUrl = apkUrl,
            versionCode = versionCode,
            testBuildNumber = buildNumber,
            commit = commit,
        )
    }

    internal fun parseChangelogVersions(raw: String): List<RemoteUpdate> {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        check(normalized.isNotBlank()) { "更新日志为空" }

        val lines = normalized.lines()
        val allHeadings =
            lines.withIndex()
                .mapNotNull { (index, line) ->
                    parseVersionHeading(line)?.let { heading -> index to heading }
                }
        check(allHeadings.isNotEmpty()) { "未找到版本标题" }

        val versionLevel = allHeadings.first().second.level
        val headings = allHeadings.filter { (_, heading) -> heading.level == versionLevel }
        return headings.mapIndexed { index, (headingIndex, heading) ->
            val nextHeadingIndex = headings.getOrNull(index + 1)?.first ?: lines.size
            val sectionLines =
                lines.subList(headingIndex + 1, nextHeadingIndex)
                    .dropLastWhile { it.isBlank() }
            val changelog =
                sectionLines
                    .joinToString("\n")
                    .trim()

            RemoteUpdate(
                versionName = heading.versionName,
                changelog = changelog,
            )
        }
    }

    fun apkUrlFor(versionName: String, channel: UpdateChannel = currentChannel()): String {
        if (channel == UpdateChannel.TEST && isApi19Flavor) return API19_ROLLING_APK_URL
        val cleanVersion =
            versionName
                .trim()
                .removePrefix("v")
                .removeSuffix("-kitkat")
                .removeSuffix("-api19")
        return if (isApi19Flavor) {
            "https://github.com/MTGA-Legacy/blbl/releases/download/v$cleanVersion-api19/blbl-android-$cleanVersion-api19-release.apk"
        } else {
            val buildChannel = if (BuildConfig.DEBUG) "debug" else "release"
            "https://cat3399.top/blbl/blbl-$cleanVersion-$buildChannel.apk"
        }
    }

    private val isApi19Flavor: Boolean
        get() = BuildConfig.FLAVOR == "kitkat"

    fun apkUrlFor(update: RemoteUpdate): String = update.apkUrl ?: apkUrlFor(update.versionName, update.channel)

    private data class VersionHeading(
        val level: Int,
        val versionName: String,
    )

    private fun parseVersionHeading(line: String): VersionHeading? {
        val trimmed = line.trim()
        val match = Regex("""^(#{1,6})\s+\[?v?([0-9]+(?:\.[0-9]+)*(?:[-+][A-Za-z0-9_.-]+)?)\]?(?:\s+.*)?$""").matchEntire(trimmed)
            ?: return null
        val level = match.groupValues[1].length
        val versionName = match.groupValues[2].trim()
        if (parseVersion(versionName) == null) return null
        return VersionHeading(level = level, versionName = versionName)
    }

    fun isRemoteNewer(
        update: RemoteUpdate,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
    ): Boolean {
        if (update.channel == UpdateChannel.TEST && update.versionCode != null) {
            return update.versionCode > currentVersionCode
        }
        return isRemoteNewer(update.versionName, currentVersionName)
    }

    fun isRemoteNewer(remoteVersionName: String, currentVersionName: String = BuildConfig.VERSION_NAME): Boolean {
        val remote = parseVersion(remoteVersionName) ?: return false
        // Unknown local versions are not comparable and must not trigger an update prompt.
        val current = parseVersion(currentVersionName) ?: return false
        return compareVersion(remote, current) > 0
    }

    suspend fun downloadApkToCache(
        context: Context,
        url: String = TEST_APK_URL,
        onProgress: (Progress) -> Unit,
    ): File {
        onProgress(Progress.Connecting)

        val dir = File(context.cacheDir, "test_update").apply { mkdirs() }
        val part = File(dir, "update.apk.part")
        val target = File(dir, "update.apk")
        runCatching { part.delete() }
        runCatching { target.delete() }

        val downloadUrl =
            if (isApi19Flavor && url == API19_ROLLING_APK_URL) {
                "$url?t=${System.currentTimeMillis()}"
            } else {
                url
            }
        val req = Request.Builder().url(downloadUrl).get().build()
        val call = okHttp.newCall(req)
        val res = call.await()
        res.use { r ->
            check(r.isSuccessful) { "HTTP ${r.statusCode()} ${r.statusMessage()}" }
            val body = r.bodyOrNull() ?: error("empty body")
            val total = body.contentLength().takeIf { it > 0 }
            withContext(Dispatchers.IO) {
                body.byteStream().use { input ->
                    FileOutputStream(part).use { output ->
                        val buf = ByteArray(32 * 1024)
                        var downloaded = 0L

                        var lastEmitAtMs = 0L
                        var speedAtMs = System.currentTimeMillis()
                        var speedBytes = 0L
                        var bytesPerSecond = 0L

                        while (true) {
                            ensureActive()
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read

                            // Speed estimate (1s window)
                            speedBytes += read
                            val nowMs = System.currentTimeMillis()
                            val speedElapsedMs = nowMs - speedAtMs
                            if (speedElapsedMs >= 1_000) {
                                bytesPerSecond = (speedBytes * 1_000L / speedElapsedMs.coerceAtLeast(1)).coerceAtLeast(0)
                                speedBytes = 0L
                                speedAtMs = nowMs
                            }

                            // UI progress: at most 5 updates per second.
                            if (nowMs - lastEmitAtMs >= 200) {
                                lastEmitAtMs = nowMs
                                onProgress(Progress.Downloading(downloadedBytes = downloaded, totalBytes = total, bytesPerSecond = bytesPerSecond))
                            }
                        }
                        output.fd.sync()
                    }
                }
            }
        }

        check(part.exists() && part.length() > 0) { "downloaded file is empty" }
        check(part.renameTo(target)) { "rename failed" }
        return target
    }

    fun installApk(context: Context, apkFile: File) {
        val uri = installUriFor(context, apkFile)
        val intent =
            Intent(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        grantInstallerReadPermissions(context, intent, uri)
        context.startActivity(intent)
    }

    @SuppressLint("SetWorldReadable")
    private fun installUriFor(context: Context, apkFile: File): Uri {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val authority = "${context.packageName}.fileprovider"
            FileProvider.getUriForFile(context, authority, apkFile)
        } else {
            apkFile.setReadable(true, false)
            Uri.fromFile(apkFile)
        }
    }

    @Suppress("DEPRECATION")
    private fun grantInstallerReadPermissions(
        context: Context,
        intent: Intent,
        uri: Uri,
    ) {
        if (uri.scheme != "content") return

        val installers =
            context.packageManager.queryIntentActivities(
                intent,
                PackageManager.MATCH_DEFAULT_ONLY,
            )
        for (installer in installers) {
            val packageName = installer.activityInfo?.packageName ?: continue
            context.grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0)
        if (b < 1024) return "${b}B"
        val kb = b / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1fKB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1fMB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2fGB", gb)
    }

    private fun parseVersion(raw: String): List<Int>? {
        val cleaned = raw.trim().removePrefix("v")
        val digitsOnly =
            cleaned.takeWhile { ch ->
                ch.isDigit() || ch == '.'
            }
        if (digitsOnly.isBlank()) return null
        val parts = digitsOnly.split('.').filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        val nums = parts.map { it.toIntOrNull() ?: return null }
        return nums
    }

    private fun compareVersion(a: List<Int>, b: List<Int>): Int {
        val max = maxOf(a.size, b.size)
        for (i in 0 until max) {
            val ai = a.getOrElse(i) { 0 }
            val bi = b.getOrElse(i) { 0 }
            if (ai != bi) return ai.compareTo(bi)
        }
        return 0
    }
}
