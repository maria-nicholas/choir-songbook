package com.choir.songbook

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 冷启动自动检查一次，设置页可手动再查。
 * 仓库必须公开，手机才能读到 update.json。
 * 歌页仍在本地；只有这一处会联网。
 */
object AppUpdate {

    const val MANIFEST_URL =
        "https://gitee.com/nicholas_dong/choir-songbook/raw/master/update.json"

    private const val PREF = "app_update"
    private const val KEY_ID = "download_id"
    private const val KEY_PENDING_URL = "pending_url"
    private const val KEY_PENDING_NAME = "pending_name"
    private const val APK_FILE = "cantico-update.apk"

    private var launchChecked = false
    private var offering = false
    private var receiver: BroadcastReceiver? = null
    private var bound: FragmentActivity? = null

    fun bind(activity: FragmentActivity) {
        if (bound === activity && receiver != null) return
        bound?.let { unbind(it) }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                pollDownload(activity)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            activity.registerReceiver(r, filter)
        }
        receiver = r
        bound = activity
    }

    fun unbind(activity: FragmentActivity) {
        val r = receiver ?: return
        if (bound !== activity) return
        try {
            activity.unregisterReceiver(r)
        } catch (_: Exception) {
        }
        receiver = null
        bound = null
    }

    /** 每次进程冷启动检查一次。没有网或地址还没配置时安静跳过。 */
    fun checkOnLaunch(activity: FragmentActivity) {
        if (launchChecked || !isConfigured() || !isOnline(activity)) return
        launchChecked = true
        activity.lifecycleScope.launch {
            val remote = load() ?: return@launch
            if (!isAlive(activity)) return@launch
            if (remote.versionCode > BuildConfig.VERSION_CODE) showOffer(activity, remote)
        }
    }

    fun checkManual(activity: FragmentActivity, onStatus: (String) -> Unit) {
        if (!isConfigured()) {
            val msg = activity.getString(R.string.update_not_configured)
            onStatus(msg)
            toast(activity, msg)
            return
        }
        if (!isOnline(activity)) {
            val msg = activity.getString(R.string.update_failed)
            onStatus(msg)
            toast(activity, msg)
            return
        }
        onStatus(activity.getString(R.string.update_checking))
        activity.lifecycleScope.launch {
            val remote = load()
            if (!isAlive(activity)) return@launch
            when {
                remote == null -> {
                    val msg = activity.getString(R.string.update_failed)
                    onStatus(msg)
                    toast(activity, msg)
                }
                remote.versionCode > BuildConfig.VERSION_CODE -> {
                    onStatus(activity.getString(R.string.update_found_title, remote.versionName))
                    showOffer(activity, remote)
                }
                else -> {
                    val msg = activity.getString(R.string.update_latest, remote.versionName)
                    onStatus(msg)
                    toast(activity, msg)
                }
            }
        }
    }

    /** 从「允许安装未知应用」返回后继续下载，并接上已经下完的包。 */
    fun onHostResume(activity: FragmentActivity) {
        pollDownload(activity)
        val prefs = prefs(activity)
        val url = prefs.getString(KEY_PENDING_URL, null) ?: return
        if (!canInstall(activity)) return
        val versionName = prefs.getString(KEY_PENDING_NAME, "").orEmpty()
        prefs.edit().remove(KEY_PENDING_URL).remove(KEY_PENDING_NAME).apply()
        startDownload(activity, url, versionName)
    }

    private fun showOffer(activity: FragmentActivity, remote: Release) {
        if (offering || !isAlive(activity)) return
        offering = true
        val builder = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_found_title, remote.versionName))
            .setOnDismissListener { offering = false }
        if (remote.apkUrl.isBlank()) {
            builder.setMessage(activity.getString(R.string.update_no_apk, remote.versionName))
            builder.setPositiveButton(android.R.string.ok, null)
        } else {
            val notes = remote.notes.ifBlank { activity.getString(R.string.update_notes_empty) }
            builder.setMessage(notes)
            builder.setPositiveButton(R.string.update_now) { _, _ -> beginDownload(activity, remote) }
            if (remote.force) {
                builder.setCancelable(false)
                builder.setNegativeButton(R.string.update_exit) { _, _ -> activity.finish() }
            } else {
                builder.setNegativeButton(R.string.update_later, null)
            }
        }
        builder.show()
    }

    private fun beginDownload(activity: FragmentActivity, remote: Release) {
        if (!isHttps(remote.apkUrl)) {
            toast(activity, activity.getString(R.string.update_failed))
            return
        }
        if (!canInstall(activity)) {
            prefs(activity).edit()
                .putString(KEY_PENDING_URL, remote.apkUrl)
                .putString(KEY_PENDING_NAME, remote.versionName)
                .apply()
            toast(activity, activity.getString(R.string.update_need_permission))
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${activity.packageName}")
            })
            return
        }
        startDownload(activity, remote.apkUrl, remote.versionName)
    }

    private fun startDownload(activity: FragmentActivity, url: String, versionName: String) {
        if (!isHttps(url)) return
        if (downloadBusy(activity)) {
            toast(activity, activity.getString(R.string.update_already_downloading))
            return
        }
        val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (dir == null) {
            toast(activity, activity.getString(R.string.update_download_failed))
            return
        }
        dir.mkdirs()
        File(dir, APK_FILE).delete()
        try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(activity.getString(R.string.update_notification_title))
                .setDescription(versionName)
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, APK_FILE)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(false)
            val id = activity.getSystemService(DownloadManager::class.java).enqueue(request)
            prefs(activity).edit().putLong(KEY_ID, id).apply()
            toast(activity, activity.getString(R.string.update_downloading))
        } catch (_: Exception) {
            toast(activity, activity.getString(R.string.update_download_failed))
        }
    }

    private fun pollDownload(activity: FragmentActivity) {
        val id = synchronized(this) {
            val current = prefs(activity).getLong(KEY_ID, -1L)
            if (current < 0L) return
            current
        }
        val dm = activity.getSystemService(DownloadManager::class.java) ?: return
        val cursor = dm.query(DownloadManager.Query().setFilterById(id)) ?: return
        val status = cursor.use {
            if (!it.moveToFirst()) -1
            else it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
        }
        val finished = status < 0 ||
            status == DownloadManager.STATUS_SUCCESSFUL ||
            status == DownloadManager.STATUS_FAILED
        if (finished) {
            synchronized(this) {
                if (prefs(activity).getLong(KEY_ID, -1L) != id) return
                prefs(activity).edit().remove(KEY_ID).apply()
            }
        }
        when (status) {
            DownloadManager.STATUS_SUCCESSFUL -> install(activity)
            DownloadManager.STATUS_FAILED -> toast(activity, activity.getString(R.string.update_download_failed))
        }
    }

    private fun downloadBusy(activity: FragmentActivity): Boolean {
        val id = prefs(activity).getLong(KEY_ID, -1L)
        if (id < 0L) return false
        val dm = activity.getSystemService(DownloadManager::class.java) ?: return false
        val cursor = dm.query(DownloadManager.Query().setFilterById(id)) ?: return false
        return cursor.use {
            if (!it.moveToFirst()) return false
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            status == DownloadManager.STATUS_PENDING ||
                status == DownloadManager.STATUS_RUNNING ||
                status == DownloadManager.STATUS_PAUSED
        }
    }

    private fun install(activity: FragmentActivity) {
        if (!isAlive(activity)) return
        val file = File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_FILE)
        if (!file.exists()) {
            toast(activity, activity.getString(R.string.update_install_missing))
            return
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            toast(activity, activity.getString(R.string.update_download_failed))
        }
    }

    private suspend fun load(): Release? = withContext(Dispatchers.IO) {
        try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun fetch(): Release? {
        val joiner = if (MANIFEST_URL.contains("?")) "&" else "?"
        val conn = (URL(MANIFEST_URL + joiner + "t=" + System.currentTimeMillis()).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json,text/plain,*/*")
            setRequestProperty("User-Agent", "ChoirSongbook/${BuildConfig.VERSION_CODE}")
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            if (conn.url.protocol != "https") return null
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(4096)
                val out = StringBuilder()
                while (out.length < 65536) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    out.append(buf, 0, n)
                }
                out.toString()
            }
            if (text.trimStart().startsWith("<")) return null
            val json = JSONObject(text)
            val code = json.optInt("versionCode", -1)
            if (code < 0) return null
            val apkUrl = json.optString("apkUrl", "").trim()
            if (apkUrl.isNotEmpty() && !isHttps(apkUrl)) return null
            return Release(
                versionCode = code,
                versionName = json.optString("versionName", code.toString()),
                notes = json.optString("notes", ""),
                apkUrl = apkUrl,
                force = json.optBoolean("force", false)
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun isConfigured(): Boolean =
        MANIFEST_URL.startsWith("https://gitee.com/") && !MANIFEST_URL.contains("YOUR_NAME")

    private fun isHttps(raw: String): Boolean {
        val uri = Uri.parse(raw)
        return uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null
    }

    private fun isOnline(activity: FragmentActivity): Boolean {
        val cm = activity.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun canInstall(activity: FragmentActivity): Boolean {
        if (Build.VERSION.SDK_INT < 26) return true
        return activity.packageManager.canRequestPackageInstalls()
    }

    private fun isAlive(activity: FragmentActivity) = !activity.isFinishing && !activity.isDestroyed

    private fun prefs(activity: FragmentActivity) =
        activity.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun toast(activity: FragmentActivity, text: String) {
        if (!isAlive(activity)) return
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
    }

    private data class Release(
        val versionCode: Int,
        val versionName: String,
        val notes: String,
        val apkUrl: String,
        val force: Boolean
    )
}
