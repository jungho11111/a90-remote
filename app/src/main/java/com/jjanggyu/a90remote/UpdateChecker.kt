package com.jjanggyu.a90remote

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object UpdateChecker {

    private const val VERSION_URL =
        "https://raw.githubusercontent.com/jungho11111/a90-remote/main/version.json"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var checkedThisLaunch = false

    fun checkOnLaunch(activity: Activity) {
        if (checkedThisLaunch) return
        checkedThisLaunch = true

        Thread {
            try {
                val conn = (URL(VERSION_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                    useCaches = false
                }
                if (conn.responseCode != 200) return@Thread
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()

                val json = JSONObject(body)
                val remoteCode = json.optInt("versionCode", 0)
                val remoteName = json.optString("versionName", "")
                val notes = json.optString("notes", "")
                val apkUrl = json.optString("apkUrl", "")

                if (remoteCode > BuildConfig.VERSION_CODE && apkUrl.isNotBlank()) {
                    mainHandler.post {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            showUpdateDialog(activity, remoteName, notes, apkUrl)
                        }
                    }
                }
            } catch (_: Throwable) {
                // 오프라인 등 오류 시 조용히 넘어간다.
            }
        }.start()
    }

    private fun showUpdateDialog(
        activity: Activity,
        versionName: String,
        notes: String,
        apkUrl: String
    ) {
        val msg = buildString {
            append("새 버전 v$versionName 이 나왔습니다.")
            if (notes.isNotBlank()) {
                append("\n\n")
                append(notes)
            }
            append("\n\n지금 바로 다운로드해서 설치할까요?")
        }

        AlertDialog.Builder(activity)
            .setTitle("업데이트 알림")
            .setMessage(msg)
            .setNegativeButton("나중에", null)
            .setPositiveButton("업데이트") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !activity.packageManager.canRequestPackageInstalls()
                ) {
                    Toast.makeText(
                        activity,
                        "이 앱의 출처 허용을 켠 뒤 다시 업데이트를 눌러 주세요.",
                        Toast.LENGTH_LONG
                    ).show()
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                    activity.startActivity(intent)
                } else {
                    downloadAndInstall(activity, apkUrl)
                }
            }
            .show()
    }

    private fun downloadAndInstall(activity: Activity, apkUrl: String) {
        val pad = (18 * activity.resources.displayMetrics.density).toInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val statusText = TextView(activity).apply {
            text = "다운로드 준비 중..."
            textSize = 14f
        }
        val progressBar = ProgressBar(
            activity,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            isIndeterminate = false
            max = 100
            progress = 0
            setPadding(0, pad / 2, 0, 0)
        }
        box.addView(statusText)
        box.addView(progressBar)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("A90 리모컨 업데이트")
            .setView(box)
            .setCancelable(false)
            .show()

        Thread {
            try {
                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 10000
                    readTimeout = 30000
                }
                val total = conn.contentLengthLong
                val outFile = File(activity.cacheDir, "A90Remote-update.apk")
                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var readTotal = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            readTotal += n
                            if (total > 0) {
                                val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 100)
                                val mbDone = readTotal / (1024.0 * 1024.0)
                                val mbAll = total / (1024.0 * 1024.0)
                                mainHandler.post {
                                    progressBar.progress = pct
                                    statusText.text = String.format(
                                        "다운로드 중... %d%% (%.1f / %.1f MB)",
                                        pct, mbDone, mbAll
                                    )
                                }
                            } else {
                                mainHandler.post {
                                    progressBar.isIndeterminate = true
                                    statusText.text = String.format(
                                        "다운로드 중... %.1f MB",
                                        readTotal / (1024.0 * 1024.0)
                                    )
                                }
                            }
                        }
                    }
                }
                conn.disconnect()

                mainHandler.post {
                    if (dialog.isShowing) dialog.dismiss()
                    installApk(activity, outFile)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (dialog.isShowing) dialog.dismiss()
                    Toast.makeText(
                        activity,
                        "다운로드 실패: ${t.message ?: "네트워크 오류"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun installApk(activity: Activity, file: File) {
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
    }
}
