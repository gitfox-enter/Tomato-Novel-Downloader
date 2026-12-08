package com.gitfox.tomanova

import android.os.Build
import android.os.Bundle
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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

        Thread { launchServer() }.start()
    }

    private fun launchServer() {
        try {
            val bin = resolveBinary()
            val dataDir = File(filesDir, "data")
            dataDir.mkdirs()

            val pb = ProcessBuilder(bin.absolutePath, "--server", "--data-dir", dataDir.absolutePath)
            pb.directory(dataDir)
            pb.redirectErrorStream(true)
            pb.environment().apply {
                put("TOMATO_WEB_ADDR", "127.0.0.1:" + port)
                put("HOME", filesDir.absolutePath)
                put("TMPDIR", cacheDir.absolutePath)
            }
            val proc = pb.start()
            serverProcess = proc

            if (!waitForHttp(port, 60)) {
                runOnUiThread { showError(buildInfo("服务启动超时（端口无响应）", bin)) }
                return
            }
            runOnUiThread { webView.loadUrl("http://127.0.0.1:" + port + "/") }
        } catch (e: Exception) {
            runOnUiThread { showError("启动失败：" + e.message + "\n\n" + e.stackTraceToString()) }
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

    private fun waitForHttp(port: Int, maxSec: Int): Boolean {
        val deadline = System.currentTimeMillis() + maxSec * 1000L
        while (System.currentTimeMillis() < deadline) {
            try {
                val conn = URL("http://127.0.0.1:" + port + "/").openConnection() as HttpURLConnection
                conn.connectTimeout = 1000
                conn.readTimeout = 1000
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..499) return true
            } catch (_: Exception) {
                // 服务尚未就绪
            }
            Thread.sleep(400)
        }
        return false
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
