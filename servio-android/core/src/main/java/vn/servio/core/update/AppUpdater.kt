package vn.servio.core.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import vn.servio.core.BuildConfig
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** One app's entry of `downloads/version.json` on the backend (written by servio-android/publish-update.ps1). */
@Serializable
data class AppRelease(val versionCode: Long, val versionName: String, val file: String, val notes: String? = null)

/**
 * In-app update for the demo APKs: the backend serves `downloads/version.json` (keyed by package name) and the APKs next
 * to it. A newer versionCode than the installed one is offered; the APK is downloaded into the cache and handed to the
 * system installer, which updates in place (same debug signing key) instead of uninstalling and reinstalling.
 */
@Singleton
class AppUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: OkHttpClient,
    private val json: Json,
) {
    /** The release to offer, or null when up to date, not published, or the backend is unreachable. */
    suspend fun newerRelease(): AppRelease? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(BuildConfig.BASE_URL + "downloads/version.json").build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val releases = json.decodeFromString<Map<String, AppRelease>>(checkNotNull(response.body).string())
                releases[context.packageName]?.takeIf { it.versionCode > installedVersionCode() }
            }
        }.getOrNull()
    }

    /** Downloads the APK, reporting 0–100 (or -1 when the size is unknown). Throws on network errors. */
    suspend fun download(release: AppRelease, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val target = File(File(context.cacheDir, DIR).apply { mkdirs() }, "update.apk")
        val request = Request.Builder().url(BuildConfig.BASE_URL + "downloads/" + release.file).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = checkNotNull(response.body)
            val total = body.contentLength()
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPercent = -2
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        val percent = if (total > 0) (done * 100 / total).toInt() else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            withContext(Dispatchers.Main) { onProgress(percent) }
                        }
                    }
                }
            }
        }
        target
    }

    /** The system installer for [apk]; it asks once to allow installs from this app. */
    fun installIntent(apk: File): Intent {
        val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun installedVersionCode(): Long {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    }

    private companion object {
        const val DIR = "updates"
        const val AUTHORITY_SUFFIX = ".updates"
    }
}

/** Its own class so it can sit next to the apps' FileProvider without a manifest clash. */
class UpdateFileProvider : FileProvider()
