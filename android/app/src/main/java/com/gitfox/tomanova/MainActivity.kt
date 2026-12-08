package com.gitfox.tomanova

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Tomanova 安卓壳：启动内置 Rust 下载器（--server 模式），再用 WebView 加载本地 Web UI。
 *
 * 关键点：Android 10 (API 29) 起应用无法从可写目录（filesDir 等）execve 二进制，
 * 只能执行 nativeLibraryDir 内的文件。因此 Rust 二进制以 jniLibs 形式打进 APK 的 lib/<abi>/，
 * 由系统解压到 nativeLibraryDir 后直接执行；assets 解压仅为旧系统兜底。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var serverProcess: Process? = null

    private val port = 18423
    private val soName = "libtomato_novel_downloader.so"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webview)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = false
        }
        // Web UI 的提示/确认走 alert/confirm，缺少 WebChromeClient 时点了也像"没反应"
        webView.webChromeClient = WebChromeClient()

        // 关键修复：WebView 自身不处理附件下载，库页的 <a href="/download/..."> 会静默丢弃。
        // 这里交给系统 DownloadManager，文件落到 内部存储/Download/Tomanova/。
        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            handleDownload(url, userAgent, contentDisposition, mimetype)
        }

        Thread { launchServer() }.start()
    }

    private fun launchServer() {
        try {
            val bin = resolveBinary()
            val dataDir = File(filesDir, "data")
            dataDir.mkdirs()

            // 输出必须重定向到文件：若挂在 PIPE 上而不读取，缓冲区写满会阻塞服务进程
            val logFile = File(dataDir, "server.log")
            val pb = ProcessBuilder(bin.absolutePath, "--server", "--data-dir", dataDir.absolutePath)
            pb.directory(dataDir)
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
            pb.environment().apply {
                put("TOMATO_WEB_ADDR", "127.0.0.1:" + port)
                put("HOME", filesDir.absolutePath)
                put("TMPDIR", cacheDir.absolutePath)
            }
            val proc = pb.start()
            serverProcess = proc

            val ready = waitForHttp(port, 150) { !proc.isAlive }
            if (!ready) {
                val why = if (proc.isAlive) "服务启动超时（端口无响应）" else "服务进程已退出"
                runOnUiThread { showError(buildInfo(why, bin) + "\n\n--- server.log ---\n" + tail(logFile, 3000)) }
                return
            }
            runOnUiThread {
                webView.loadUrl("http://127.0.0.1:" + port + "/")
                // 服务已就绪后做一次兜底重载，避免首次请求落在静态资源未就绪的瞬间
                webView.postDelayed({
                    if (this::webView.isInitialized) webView.reload()
                }, 1500)
            }
        } catch (e: Exception) {
            runOnUiThread { showError("启动失败：" + e.message + "\n\n" + e.stackTraceToString()) }
        }
    }

    /**
     * 把 Web UI 的下载链接交给系统 DownloadManager。
     *
     * DownloadManager 的实际写盘由 system_server 完成，因此即便 targetSdk 34、没有
     * MANAGE_EXTERNAL_STORAGE，也能直接落到公共 Download 目录；同时自带进度通知，
     * 用户点一下就有明确反馈，不再"没反应"。
     */
    private fun handleDownload(url: String, userAgent: String?, contentDisposition: String?, mimetype: String?) {
        val fallbackName = URLUtil.guessFileName(url, contentDisposition, mimetype)
        try {
            val uri = Uri.parse(url)
            var name = uri.lastPathSegment?.let { Uri.decode(it) } ?: ""
            if (name.isBlank() || !name.contains('.')) name = fallbackName
            name = name.replace('/', '_').replace('\\', '_').trim()
            if (name.isBlank()) name = "tomanova_download"

            val request = DownloadManager.Request(uri)
                .setTitle(name)
                .setDescription("Tomanova")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Tomanova/" + name)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
            if (!userAgent.isNullOrBlank()) request.addRequestHeader("User-Agent", userAgent)
            if (!mimetype.isNullOrBlank()) request.setMimeType(mimetype)

            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(request)
            runOnUiThread {
                Toast.makeText(this, "开始下载：" + name + "\n保存到 下载/Tomanova", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this, "下载失败：" + e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * 解析可执行文件路径。
     * 1) nativeLibraryDir（Android 10+ 唯一允许 execve 的位置）
     * 2) 旧系统兜底：从 assets 解压到 filesDir/bin
     */
    private fun resolveBinary(): File {
        val fromLib = File(applicationInfo.nativeLibraryDir, soName)
        if (fromLib.exists() && fromLib.length() > 0) {
            fromLib.setExecutable(true, false)
            return fromLib
        }

        val binDir = File(filesDir, "bin")
        binDir.mkdirs()
        val dest = File(binDir, "tomato-novel-downloader")
        if (dest.exists() && dest.length() > 0) return dest

        val abi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        } else {
            @Suppress("DEPRECATION")
            Build.CPU_ABI ?: "arm64-v8a"
        }
        val candidates = listOf(
            abi + "/tomato-novel-downloader",
            "tomato-novel-downloader",
            soName
        )
        for (name in candidates) {
            try {
                assets.open(name).use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                }
                dest.setExecutable(true, false)
                dest.setReadable(true, false)
                dest.setWritable(false, false)
                return dest
            } catch (_: Exception) {
                // 尝试下一个候选
            }
        }
        throw IllegalStateException(
            "未找到内置下载器二进制（ABI=" + abi + "，nativeLibraryDir 中无 " + soName + "）"
        )
    }

    private fun buildInfo(title: String, bin: File): String {
        val abis = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Build.SUPPORTED_ABIS.joinToString(", ")
        } else {
            @Suppress("DEPRECATION") Build.CPU_ABI
        }
        return title + "\n\n" +
            "ABI: " + abis + "\n" +
            "二进制: " + bin.absolutePath + "\n" +
            "存在: " + bin.exists() + "  大小: " + (if (bin.exists()) bin.length() else 0) + "\n" +
            "nativeLibraryDir: " + applicationInfo.nativeLibraryDir + "\n" +
            "可执行: " + bin.canExecute()
    }

    private fun waitForHttp(port: Int, maxSec: Int, aborted: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + maxSec * 1000L
        Thread.sleep(600)
        while (System.currentTimeMillis() < deadline) {
            if (aborted()) return false
            try {
                val conn = URL("http://127.0.0.1:" + port + "/").openConnection() as HttpURLConnection
                conn.connectTimeout = 1500
                conn.readTimeout = 1500
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = false
                val code = conn.responseCode
                conn.disconnect()
                if (code > 0) return true
            } catch (_: Exception) {
                // 服务尚未就绪，继续等待
            }
            Thread.sleep(500)
        }
        return false
    }

    private fun tail(file: File, max: Int): String {
        return try {
            if (!file.exists()) "(无日志文件)" else {
                val text = file.readText()
                if (text.length <= max) text else text.substring(text.length - max)
            }
        } catch (e: Exception) {
            "(读取日志失败: " + e.message + ")"
        }
    }

    private fun showError(msg: String) {
        val html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>" +
            "<body style='font-family:sans-serif;padding:20px'>" +
            "<h2 style='color:#E94B3C'>Tomanova 启动失败</h2>" +
            "<pre style='color:#c00;font-size:12px;white-space:pre-wrap;word-break:break-all'>" + msg + "</pre>" +
            "</body></html>"
        webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        serverProcess?.destroy()
        try {
            serverProcess?.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) {
            // 忽略
        }
        super.onDestroy()
    }
}
