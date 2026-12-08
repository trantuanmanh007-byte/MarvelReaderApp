package com.manh.marvelreader

import android.app.ProgressDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

object AppUpdater {

    private const val GITHUB_REPO = "trantuanmanh007-byte/MarvelReaderApp"
    private const val API_URL = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun checkUpdate(context: Context, isManualCheck: Boolean = false) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("marvel_reader_prefs", Context.MODE_PRIVATE)
        val lastSavedTag = prefs.getString("current_installed_tag", "v1.0.0").orEmpty()

        try {
            val req = Request.Builder()
                .url(API_URL)
                .header("User-Agent", "MarvelReaderApp")
                .header("Accept", "application/vnd.github.v3+json")
                .build()

            httpClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    if (isManualCheck) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, "Chưa có bản phát hành Release nào trên GitHub.", Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@withContext
                }

                val json = JSONObject(response.body?.string().orEmpty())
                val remoteTag = json.optString("tag_name", "")
                val releaseNotes = json.optString("body", "Có bản cập nhật mới.")

                val assets = json.optJSONArray("assets")
                var downloadUrl = ""
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk")) {
                            downloadUrl = asset.optString("browser_download_url", "")
                            break
                        }
                    }
                }

                if (remoteTag.isNotBlank() && downloadUrl.isNotBlank() && remoteTag != lastSavedTag) {
                    withContext(Dispatchers.Main) {
                        showUpdateDialog(context, remoteTag, releaseNotes, downloadUrl)
                    }
                } else if (isManualCheck) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "Bạn đang dùng phiên bản mới nhất ($lastSavedTag)!", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (e: Exception) {
            if (isManualCheck) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Lỗi kiểm tra OTA: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showUpdateDialog(context: Context, newTag: String, notes: String, downloadUrl: String) {
        AlertDialog.Builder(context)
            .setTitle("Bản cập nhật mới ($newTag)")
            .setMessage("Đã có phiên bản mới từ GitHub.\n\n$notes\n\nBạn có muốn tải và cài đặt ngay không?")
            .setPositiveButton("Cập nhật ngay") { _, _ ->
                downloadAndInstallApk(context, newTag, downloadUrl)
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun downloadAndInstallApk(context: Context, newTag: String, downloadUrl: String) {
        val progressDialog = ProgressDialog(context).apply {
            setTitle("Đang tải bản cập nhật...")
            setMessage("Vui lòng đợi trong giây lát...")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            isIndeterminate = false
            max = 100
            setCancelable(false)
            show()
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val req = Request.Builder()
                    .url(downloadUrl)
                    .header("User-Agent", "MarvelReaderApp")
                    .build()

                val apkFile = File(context.cacheDir, "update.apk")
                if (apkFile.exists()) apkFile.delete()

                httpClient.newCall(req).execute().use { response ->
                    if (!response.isSuccessful) throw IllegalStateException("Lỗi tải APK (${response.code})")

                    val body = response.body ?: throw IllegalStateException("Phản hồi rỗng")
                    val totalBytes = body.contentLength()
                    var bytesDownloaded: Long = 0

                    body.byteStream().use { input ->
                        FileOutputStream(apkFile).use { output ->
                            val buffer = ByteArray(16 * 1024)
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                output.write(buffer, 0, read)
                                bytesDownloaded += read
                                if (totalBytes > 0) {
                                    val progress = ((bytesDownloaded * 100) / totalBytes).toInt()
                                    withContext(Dispatchers.Main) {
                                        progressDialog.progress = progress
                                    }
                                }
                            }
                        }
                    }
                }

                context.getSharedPreferences("marvel_reader_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("current_installed_tag", newTag)
                    .apply()

                withContext(Dispatchers.Main) {
                    progressDialog.dismiss()
                    launchPackageInstaller(context, apkFile)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    progressDialog.dismiss()
                    Toast.makeText(context, "Lỗi tải cập nhật: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun launchPackageInstaller(context: Context, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!context.packageManager.canRequestPackageInstalls()) {
                Toast.makeText(context, "Vui lòng cấp quyền cài đặt để hoàn tất cập nhật!", Toast.LENGTH_LONG).show()
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return
            }
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.provider",
            apkFile
        )

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }
}
