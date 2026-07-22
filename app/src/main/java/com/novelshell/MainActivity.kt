package com.novelshell

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : Activity() {

    companion object {
        const val BASE_URL = "http://159.75.187.213:3100/"
        const val IMMERSIVE_PATH_HINT = "read.html"
        /** 与站点纸色一致，任何露底区域都不显黑 */
        val PAPER_COLOR = Color.parseColor("#faf8f4")
    }

    /** 根容器：padding 作用在它上面（WebView 自身的 setPadding 不能可靠内缩网页内容） */
    private lateinit var root: FrameLayout
    private lateinit var webView: WebView

    private var immersive = false
    /** 网页上报的当前主题是否为深色（决定系统栏图标明暗） */
    private var darkTheme = false
    /** 系统栏可见时的尺寸快照；隐藏系统栏时部分 ROM 会分发 0 值 insets，只记录非零快照 */
    private var barTop = 0
    private var barBottom = 0

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // edge-to-edge：根布局全幅绘制到系统栏区域，沉浸时网页背景铺满全屏
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        // 刘海屏：允许内容绘制到挖孔/刘海区域，避免隐藏状态栏时该区域露黑
        window.attributes.layoutInDisplayCutoutMode =
            android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES

        root = FrameLayout(this)
        root.setBackgroundColor(PAPER_COLOR)
        webView = WebView(this)
        webView.setBackgroundColor(PAPER_COLOR)
        root.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)

        // 只负责记录系统栏尺寸，再按当前模式统一套用 UI
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            if (bars.top > 0 || bars.bottom > 0) {
                barTop = bars.top
                barBottom = bars.bottom
            }
            applyUi(immersive)
            insets
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true // 书架/阅读设置依赖 localStorage
            setSupportMultipleWindows(true) // 让 target=_blank 走 onCreateWindow，转回主 WebView
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // 站内导航全部留在 WebView 内
                view.loadUrl(request.url.toString())
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                val isReader = url?.contains(IMMERSIVE_PATH_HINT) == true
                if (isReader) {
                    // 兜底纸色，再异步取网页真实主题色精确同步
                    applyThemeColor(PAPER_COLOR, dark = false)
                    view.evaluateJavascript(
                        "(function(){var s=getComputedStyle(document.body);return JSON.stringify({bg:s.backgroundColor,dark:document.body.dataset.dark==='1'});})()"
                    ) { result ->
                        val json = result?.trim()?.removeSurrounding("\"")
                            ?.replace("\\\"", "\"") ?: return@evaluateJavascript
                        try {
                            val obj = org.json.JSONObject(json)
                            val bg = obj.optString("bg")
                            val dark = obj.optBoolean("dark")
                            if (bg.isNotEmpty()) runOnUiThread { applyThemeColor(parseCssColor(bg), dark) }
                        } catch (_: Exception) { }
                    }
                } else {
                    applyThemeColor(PAPER_COLOR, dark = false)
                }
                // 不主动切换沉浸，由网页控件显隐时通过 Bridge 控制
                applyUi(false)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                // target=_blank：截获新窗口请求的 URL，在主 WebView 内打开
                val temp = WebView(view.context)
                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        view.loadUrl(request.url.toString())
                        return true
                    }
                }
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = temp
                resultMsg.sendToTarget()
                return true
            }
        }

        webView.addJavascriptInterface(NativeShellBridge(), "NativeShell")

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            webView.loadUrl(BASE_URL)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    /**
     * 唯一 UI 入口：系统栏显隐 + 内容 padding + 图标外观。
     * 沉浸：用旧版 SYSTEM_UI_FLAG 隐藏状态栏/导航栏（部分 ROM 上 WindowInsetsController.hide 会露黑）。
     * 非沉浸：恢复系统栏、padding = 系统栏高度。
     */
    @Suppress("DEPRECATION")
    private fun applyUi(immersive: Boolean) {
        this.immersive = immersive
        val decor = window.decorView
        if (immersive) {
            decor.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
            root.setPadding(0, 0, 0, 0)
        } else {
            decor.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            root.setPadding(0, barTop, 0, barBottom)
        }
        // 系统栏图标明暗跟随当前主题：浅色底深色图标，深色底浅色图标
        val controller = WindowCompat.getInsetsController(window, decor)
        controller.isAppearanceLightStatusBars = !darkTheme
        controller.isAppearanceLightNavigationBars = !darkTheme
    }

    /**
     * 双保险：把系统栏、窗口、根布局、WebView 背景全部染成网页当前阅读背景色。
     * 即使某些 ROM 上隐藏系统栏不生效，状态栏区域显示的也是阅读背景色。
     */
    private fun applyThemeColor(color: Int, dark: Boolean) {
        darkTheme = dark
        window.statusBarColor = color
        window.navigationBarColor = color
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(color))
        if (::root.isInitialized) root.setBackgroundColor(color)
        if (::webView.isInitialized) webView.setBackgroundColor(color)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
    }

    /** 把 CSS 颜色（#faf8f4 或 getComputedStyle 的 rgb(r, g, b)）解析为 Android Color */
    private fun parseCssColor(css: String): Int = try {
        if (css.startsWith("#")) {
            Color.parseColor(css)
        } else {
            val m = Regex("""rgba?\(\s*(\d+)[,\s]+(\d+)[,\s]+(\d+)""").find(css)
            if (m != null) {
                val (r, g, b) = m.destructured
                Color.rgb(r.toInt(), g.toInt(), b.toInt())
            } else PAPER_COLOR
        }
    } catch (_: Exception) { PAPER_COLOR }

    /** 网页侧桥：window.NativeShell.* */
    inner class NativeShellBridge {
        @JavascriptInterface
        fun enterImmersive() = runOnUiThread { applyUi(true) }

        @JavascriptInterface
        fun exitImmersive() = runOnUiThread { applyUi(false) }

        /** 网页上报当前阅读背景色与明暗（如 #faf8f4 米纸 / #e9f0e1 青纸 / #161513 夜纸） */
        @JavascriptInterface
        fun setThemeColor(color: String, dark: Boolean) = runOnUiThread {
            try {
                applyThemeColor(Color.parseColor(color), dark)
            } catch (e: IllegalArgumentException) {
                // 非法颜色值忽略
            }
        }
    }
}
