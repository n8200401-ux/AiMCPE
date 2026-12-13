package com.chesslens

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

class EngineLine(val depth: Int, val mate: Boolean, val value: Int, val pv: List<String>)
class EngineResult(val id: Int, val fen: String, val done: Boolean, val lines: List<EngineLine>)

/** Stockfish (WASM) hosted in an off-screen WebView. All methods must be called on the main thread. */
@SuppressLint("SetJavaScriptEnabled")
class Engine(ctx: Context, private val onReady: () -> Unit, private val onResult: (EngineResult) -> Unit, private val onError: (String) -> Unit) {
    val view = WebView(ctx)
    private var ready = false
    private var queued: String? = null

    init {
        view.settings.javaScriptEnabled = true
        view.addJavascriptInterface(Bridge(), "Android")
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, req: WebResourceRequest): WebResourceResponse? {
                if (req.url.host != HOST) return null
                val name = req.url.lastPathSegment ?: return null
                val mime = when (name.substringAfterLast('.')) {
                    "html" -> "text/html"; "js" -> "text/javascript"; "wasm" -> "application/wasm"; else -> "text/plain"
                }
                return try {
                    WebResourceResponse(mime, if (mime == "application/wasm") null else "utf-8", ctx.assets.open("engine/$name"))
                } catch (e: Exception) {
                    WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), "".byteInputStream())
                }
            }
        }
        view.loadUrl("https://$HOST/index.html")
    }

    fun analyze(id: Int, fen: String, ms: Int) {
        val js = "analyze($id, ${JSONObject.quote(fen)}, $ms)"
        if (ready) view.evaluateJavascript(js, null) else queued = js
    }

    fun destroy() { view.destroy() }

    private inner class Bridge {
        @JavascriptInterface fun onReady() {
            view.post { ready = true; queued?.let { view.evaluateJavascript(it, null) }; queued = null; this@Engine.onReady() }
        }

        @JavascriptInterface fun onError(msg: String) { this@Engine.onError(msg) }

        @JavascriptInterface fun onResult(json: String) {
            val o = JSONObject(json)
            val arr = o.getJSONArray("lines")
            val lines = (0 until arr.length()).map { i ->
                val l = arr.getJSONObject(i)
                val pv = l.getJSONArray("pv")
                EngineLine(l.getInt("depth"), l.getString("type") == "mate", l.getInt("value"), (0 until pv.length()).map { pv.getString(it) })
            }
            this@Engine.onResult(EngineResult(o.getInt("id"), o.getString("fen"), o.getBoolean("done"), lines))
        }
    }

    companion object { private const val HOST = "chesslens.local" }
}
