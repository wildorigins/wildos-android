package io.wildos.link

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.wildos.link.proto.GANGER
import io.wildos.link.proto.Job
import io.wildos.link.proto.Preview
import io.wildos.link.proto.PreviewProxy
import io.wildos.link.proto.Types
import io.wildos.link.proto.tunnel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import java.io.IOException

/** What the job's own dev server on the PC shows, in the phone's hands. */
@Composable
fun ColumnScope.PreviewPart(job: Job, preview: Preview?, opened: Boolean, jobs: Jobs) {
    // A server may have started since the job was opened.
    LaunchedEffect(job.line, job.state, jobs.reach) { if (jobs.live) Agents.load(job.id) }
    if (!jobs.live) return AwayBar(jobs)
    if (preview == null) return if (opened) Empty(null, null, stringResource(R.string.no_preview)) else Loading()
    key(jobs.pc, job.id, preview.port) {
        var proxy by remember { mutableStateOf<PreviewProxy?>(null) }
        LaunchedEffect(Unit) {
            proxy = withContext(Dispatchers.IO) {
                try {
                    PreviewProxy(preview.port) {
                        val engine = Link.engine ?: throw IOException("The link is not running")
                        engine.openStream(jobs.pc, Types.GANGER_STREAM) { put("kind", "preview"); put("job", job.id); put("port", preview.port) }.tunnel()
                    }
                } catch (_: IOException) {
                    null
                }
            }
        }
        DisposableEffect(Unit) { onDispose { proxy?.let { Thread(it::close).start() } } }
        proxy?.let { Browser(it, preview) }
    }
}

@Composable
private fun ColumnScope.Browser(proxy: PreviewProxy, preview: Preview) {
    var at by remember { mutableStateOf(preview.url) }
    var failed by remember { mutableStateOf(false) }
    var canGoBack by remember { mutableStateOf(false) }
    var crashes by remember { mutableIntStateOf(0) }
    var view by remember { mutableStateOf<WebView?>(null) }
    BackHandler(canGoBack) { view?.goBack() }
    Column(Modifier.weight(1f).padding(16.dp, 0.dp, 16.dp, 14.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White)) {
        Row(Modifier.fillMaxWidth().background(Color(0xffeceef2)).heightIn(min = 40.dp).padding(start = 13.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Glyph(Icons.lock, Color(0xff4b505b), 15)
            Code(at.substringAfter("://").trimEnd('/'), 12.5f, Modifier.weight(1f), Color(0xff4b505b), lines = 1)
            IconButton(Icons.again, stringResource(R.string.try_again), 40, ink = Color(0xff4b505b)) {
                failed = false
                view?.reload()
            }
        }
        if (failed) return@Column Empty(null, null, stringResource(R.string.page_failed), Color(0xff4b505b))
        key(crashes) {
            AndroidView(
                { context ->
                    WebView(context).also { web ->
                        view = web
                        web.guard(proxy, object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(web: WebView, request: WebResourceRequest): Boolean {
                                if (ours(proxy, request.url)) return false
                                if (request.hasGesture() && request.url.scheme in setOf("http", "https") && !loopback(request.url)) try {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, request.url))
                                } catch (_: android.content.ActivityNotFoundException) {
                                }
                                return true
                            }

                            override fun shouldInterceptRequest(web: WebView, request: WebResourceRequest) = barred(proxy, request.url)

                            override fun doUpdateVisitedHistory(web: WebView, url: String, again: Boolean) {
                                // The port on this phone means nothing to anybody.
                                at = url.replaceFirst(proxy.origin, "http://localhost:${preview.port}")
                                canGoBack = web.canGoBack()
                            }

                            override fun onReceivedError(web: WebView, request: WebResourceRequest, error: WebResourceError) {
                                if (!request.isForMainFrame) return
                                Log.i(Link.TAG, "The preview did not load: ${error.description}")
                                failed = true
                            }

                            override fun onReceivedHttpError(web: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                if (request.isForMainFrame && response.statusCode == 502) failed = true
                            }

                            // A page that runs out of memory takes only itself down.
                            override fun onRenderProcessGone(web: WebView, detail: RenderProcessGoneDetail): Boolean {
                                crashes++
                                failed = true
                                return true
                            }
                        })
                        val path = Uri.parse(preview.url).run { (encodedPath ?: "/").ifEmpty { "/" } + (encodedQuery?.let { "?$it" } ?: "") }
                        CookieManager.getInstance().setCookie(proxy.origin, "${PreviewProxy.COOKIE}=${proxy.secret}; Path=/; HttpOnly; SameSite=Strict") { web.loadUrl(proxy.origin + path) }
                    }
                },
                Modifier.fillMaxSize(),
                onRelease = {
                    view = null
                    it.destroy()
                },
            )
        }
    }
}

private fun loopback(url: Uri) = url.host.orEmpty().lowercase().let { it == "localhost" || it.endsWith(".localhost") || it.startsWith("127.") || it == "0.0.0.0" || it.contains("::") || it == "[::1]" }
private fun ours(proxy: PreviewProxy, url: Uri) = "${url.scheme}://${url.host}:${url.port}" == proxy.origin

/** The secret cookie would go to any port of this phone, so nothing else on it is asked for anything. */
private fun barred(proxy: PreviewProxy, url: Uri): WebResourceResponse? =
    if (loopback(url) && !ours(proxy, url)) WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArray(0).inputStream()) else null

private var held = ""

@SuppressLint("SetJavaScriptEnabled")
private fun WebView.guard(proxy: PreviewProxy, client: WebViewClient) {
    // One job's page must not find what another one's left behind.
    if (held != proxy.secret) {
        held = proxy.secret
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
        clearCache(true)
    }
    webViewClient = client
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        setGeolocationEnabled(false)
        setSupportMultipleWindows(false)
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        builtInZoomControls = true
        displayZoomControls = false
        useWideViewPort = true
        loadWithOverviewMode = true
        saveFormData = false
    }
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
    ServiceWorkerController.getInstance().apply {
        serviceWorkerWebSettings.allowFileAccess = false
        serviceWorkerWebSettings.allowContentAccess = false
        setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest) = barred(proxy, request.url)
        })
    }
}
