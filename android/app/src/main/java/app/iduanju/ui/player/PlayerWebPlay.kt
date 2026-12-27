package app.iduanju.ui.player

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.iduanju.core.tvbox.SniffRules
import app.iduanju.ui.components.gradientBorderBrush
import app.iduanju.ui.components.pressClick
import app.iduanju.ui.theme.IdjDarkColors
import java.io.ByteArrayInputStream

/**
 * Web-play fallback: the sniffed play page in a full-screen WebView (the same browser
 * environment the user verified plays), entered only after the native 403 ladder is
 * exhausted. Ads/popups use the config ad rules from sniffing; HTML5 fullscreen, back
 * (fullscreen first, then exit), episode picking and orientation stay in app chrome.
 * Exiting returns to the error card; the view is destroyed on dispose so no audio leaks.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun WebPlayOverlay(session: PlayerSession, ui: PlayerUi, activity: Activity?, label: String, landscape: Boolean) {
    val req = session.webPlay ?: return
    var showEpisodes by remember(req) { mutableStateOf(false) }
    var customView by remember(req) { mutableStateOf<View?>(null) }
    var customCallback by remember(req) { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    var progress by remember(req) { mutableIntStateOf(0) }
    var pageError by remember(req) { mutableStateOf<String?>(null) }
    var webStatus by remember(req) { mutableStateOf("加载中") }
    var webView by remember(req) { mutableStateOf<WebView?>(null) }
    var forcedLandscape by remember(req) { mutableStateOf(false) }

    fun exitFullscreen() {
        runCatching { customCallback?.onCustomViewHidden() }
        customView = null; customCallback = null
        if (forcedLandscape) { forcedLandscape = false; setLandscape(activity, ui, false) }
    }
    BackHandler {
        when {
            customView != null -> exitFullscreen()
            showEpisodes -> showEpisodes = false
            else -> session.closeWebPlay()
        }
    }
    DisposableEffect(req) {
        keepScreenOn(activity, true)
        onDispose {
            keepScreenOn(activity, false)
            if (forcedLandscape) setLandscape(activity, ui, false)
            runCatching { customCallback?.onCustomViewHidden() }
            webView?.let { w ->
                w.webViewClient = WebViewClient()
                w.webChromeClient = null
                w.stopLoading()
                w.loadUrl("about:blank")
                w.onPause()
                (w.parent as? ViewGroup)?.removeView(w)
                w.removeAllViews()
                w.destroy()
            }
            webView = null
        }
    }
    // Backgrounded web play must not keep sounding.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, req) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    webView?.evaluateJavascript(
                        "document.querySelectorAll('video,audio').forEach(function(v){try{v.pause()}catch(e){}})", null,
                    )
                    webView?.onPause()
                }
                Lifecycle.Event.ON_RESUME -> webView?.onResume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        key(req.url, req.epIndex) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        webView = this
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            mediaPlaybackRequiresUserGesture = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            loadWithOverviewMode = false
                            useWideViewPort = false
                            builtInZoomControls = false
                            displayZoomControls = false
                            allowFileAccess = false
                            allowContentAccess = false
                            javaScriptCanOpenWindowsAutomatically = false
                            setSupportMultipleWindows(false)
                            cacheMode = WebSettings.LOAD_DEFAULT
                            userAgentString = (req.webHeaders.entries.firstOrNull { it.key.equals("user-agent", true) } ?: req.headers.entries.firstOrNull { it.key.equals("user-agent", true) })?.value
                                ?: "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                        }
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(this, true)
                        listOf(req.webHeaders, req.headers).forEach { hs ->
                            hs.entries.firstOrNull { it.key.equals("cookie", true) }?.value
                                ?.split(';')?.forEach { cm.setCookie(req.url, it.trim()) }
                        }
                        fun injectHelper(view: WebView) {
                            // Inject early and repeatedly: onPageFinished can be delayed for a
                            // long time by ad/analytics subresources, which left the page
                            // untouched (poster wall + announcement + banner) on device.
                            listOf(300L, 1_000L, 2_000L, 3_500L, 5_000L, 8_000L, 12_000L, 20_000L).forEach { delay ->
                                view.postDelayed({
                                    if (webView === view) view.evaluateJavascript(WEB_PLAY_HELPER) { r ->
                                        val parts = r?.trim('"')?.split('|').orEmpty()
                                        val state = when (parts.getOrNull(0)) {
                                            "playing" -> "播放中"
                                            "paused" -> "已暂停，点页面播放"
                                            "error" -> "页面播放器报错"
                                            else -> "加载中"
                                        }
                                        val diag = listOf(
                                            parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let { "视频$it" },
                                            parts.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { "框$it" },
                                            parts.getOrNull(3)?.takeIf { it.isNotEmpty() },
                                        ).filterNotNull().joinToString(" · ")
                                        webStatus = if (diag.isEmpty()) state else "$state · $diag"
                                    }
                                }, delay)
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                progress = newProgress
                                if (newProgress >= 60 && view != null) injectHelper(view)
                            }
                            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                                if (customView != null) { callback.onCustomViewHidden(); return }
                                customView = view; customCallback = callback
                                if (!landscape) { forcedLandscape = true; setLandscape(activity, ui, true) }
                            }
                            override fun onHideCustomView() = exitFullscreen()
                            override fun onJsAlert(v: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                                result?.cancel(); return true
                            }
                            override fun onJsConfirm(v: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                                result?.cancel(); return true
                            }
                            override fun onJsPrompt(v: WebView?, url: String?, message: String?, default: String?, result: android.webkit.JsPromptResult?): Boolean {
                                result?.cancel(); return true
                            }
                            override fun onPermissionRequest(request: android.webkit.PermissionRequest?) { request?.deny() }
                            override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                val host = request.url.host.orEmpty().lowercase()
                                val dest = request.requestHeaders.entries.firstOrNull { it.key.equals("sec-fetch-dest", true) }?.value
                                val pageHost = runCatching { java.net.URI(req.url).host.orEmpty().lowercase() }.getOrDefault("")
                                // Config ad rules plus cross-origin ad frames; media/data/blob pass untouched.
                                return if (host.isNotEmpty() && (SniffRules.isAd(host, req.ads) ||
                                        (dest == "iframe" && pageHost.isNotEmpty() && host != pageHost && !host.endsWith(".$pageHost")))) {
                                    WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                } else null
                            }
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val scheme = request.url.scheme?.lowercase()
                                return scheme != "http" && scheme != "https" // app links/popups never leave
                            }
                            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                pageError = null
                                if (url != "about:blank") injectHelper(view)
                            }
                            override fun onPageFinished(view: WebView, url: String) {
                                if (url == "about:blank") return
                                // Same click scripts the sniffer ran, then the helper: hide in-page
                                // ad banners/announcement overlays (config host rules cannot see
                                // same-page DOM ads), scroll the player into view and autoplay
                                // with sound, retrying while the site player builds itself.
                                req.webScripts.forEachIndexed { i, s ->
                                    view.postDelayed({ if (webView === view) view.evaluateJavascript(s, null) }, 300L * i)
                                }
                                injectHelper(view)
                            }
                            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                if (request.isForMainFrame) pageError = "网页加载失败（${error.errorCode}），可刷新或返回重试原生"
                            }
                            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) = handler.cancel()
                            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                                pageError = "网页播放进程已退出，可刷新或返回重试原生"
                                return true
                            }
                        }
                        loadUrl(req.url, req.webHeaders.filterKeys {
                            !it.equals("user-agent", true) && !it.equals("cookie", true) &&
                                !it.startsWith("sec-", true) && !it.equals("x-idj-diag", true)
                        })
                    }
                },
                modifier = Modifier.fillMaxSize().padding(top = if (customView == null) 52.dp else 0.dp),
            )
        }
        customView?.let { cv ->
            AndroidView(
                factory = { (cv.parent as? ViewGroup)?.removeView(cv); cv },
                modifier = Modifier.fillMaxSize().background(Color.Black),
            )
        }
        if (customView == null) {
            Row(
                Modifier.fillMaxWidth().statusBarsPadding().height(52.dp)
                    .background(Color(0xFF14161B).copy(alpha = 0.92f))
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WebPill("返回") { session.closeWebPlay() }
                Column(Modifier.weight(1f)) {
                    Text(label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("网页播放 · $webStatus", color = IdjDarkColors.accent, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                WebPill("刷新") { pageError = null; webView?.reload() }
                WebPill(if (landscape) "竖屏" else "横屏") { setLandscape(activity, ui, !landscape) }
                if (session.episodes.size > 1) WebPill("选集") { showEpisodes = !showEpisodes }
            }
            if (progress in 1..99) {
                Box(Modifier.fillMaxWidth().statusBarsPadding().padding(top = 52.dp).height(2.dp).background(Color.White.copy(0.12f))) {
                    Box(Modifier.fillMaxWidth(progress / 100f).fillMaxHeight().background(IdjDarkColors.accent))
                }
            }
        }
        pageError?.let { msg ->
            Column(
                Modifier.align(Alignment.Center).padding(28.dp).widthIn(max = 320.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xFF1A1C22).copy(alpha = 0.94f))
                    .border(0.5.dp, gradientBorderBrush(Color.White.copy(alpha = 0.08f)), RoundedCornerShape(20.dp))
                    .padding(horizontal = 22.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(msg, color = Color.White.copy(0.92f), fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WebPill("返回") { session.closeWebPlay() }
                    WebPill("刷新网页") { pageError = null; webView?.reload() }
                }
            }
        }
        if (showEpisodes && customView == null) {
            Column(
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(240.dp)
                    .background(Color(0xFF14161B).copy(alpha = 0.96f))
                    .statusBarsPadding().padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("选集", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    WebPill("关闭") { showEpisodes = false }
                }
                session.line?.name?.takeIf { it.isNotBlank() }?.let {
                    Text("当前线路：$it", color = Color.White.copy(0.55f), fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                }
                Spacer(Modifier.height(10.dp))
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    session.episodes.forEachIndexed { i, ep ->
                        val current = i == session.epIndex
                        Box(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                .background(if (current) IdjDarkColors.accent.copy(0.22f) else Color.White.copy(0.07f))
                                .pressClick(0.97f, label = "第${ep.ep}集") { showEpisodes = false; session.selectFromWeb(i) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Text(
                                ep.title.ifBlank { "第 ${ep.ep} 集" },
                                color = if (current) IdjDarkColors.accent else Color.White.copy(0.88f),
                                fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WebPill(text: String, onClick: () -> Unit) {
    Box(
        Modifier.clip(CircleShape).background(Color.White.copy(alpha = 0.12f))
            .pressClick(0.94f, label = text, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/**
 * In-page helper for web play: config ad-host rules cannot hide same-page DOM banners,
 * announcement modals or app-download bars, and the player can sit below the fold behind
 * them. Hide fixed bottom banners and full-screen overlays without a video, close
 * announcement dialogs, scroll the player into view, click its play affordance and play
 * unmuted. Returns playing/paused/error/none for the chrome status line.
 */
private const val WEB_PLAY_HELPER = """
(function(){
  function diag(state){
    var v=document.querySelectorAll('video').length;
    var f=document.querySelectorAll('iframe').length;
    var t=(document.title||'').slice(0,24);
    return state+'|'+v+'|'+f+'|'+t;
  }
  try{
    if(!window.__idjWpStyle){
      var st=document.createElement('style'); st.id='idj-wp-style';
      st.textContent='#site-announcement{display:none!important}';
      (document.head||document.documentElement).appendChild(st);
      window.__idjWpStyle=1;
    }
    function clean(){
      try{
        var ann=document.getElementById('site-announcement');
        if(ann) ann.style.setProperty('display','none','important');
        document.querySelectorAll('iframe').forEach(function(fr){
          try{ var src=fr.src||''; if(src && src.indexOf(location.host)<0) fr.style.display='none'; }catch(e){}
        });
        var vw=window.innerWidth, vh=window.innerHeight;
        document.querySelectorAll('body *').forEach(function(el){
          try{
            if(el.querySelector && el.querySelector('video')) return;
            var cs=getComputedStyle(el); if(cs.position!=='fixed') return;
            var r=el.getBoundingClientRect(); if(r.width<vw*0.6||r.height<24) return;
            if(r.bottom>vh-8 && r.height<vh*0.35){ el.style.setProperty('display','none','important'); return; }
            if(r.width>vw*0.85 && r.height>vh*0.6){
              var btn=el.querySelector('button,[class*=close]');
              if(btn) btn.click();
              el.style.setProperty('display','none','important');
            }
          }catch(e){}
        });
        // Click skip/close affordances (preroll ads, announcements).
        document.querySelectorAll('button,[class*=skip],[class*=close]').forEach(function(b){
          try{
            var tx=(b.textContent||'').trim();
            if(tx.indexOf('跳过')>=0 || /^skip/i.test(tx)) b.click();
          }catch(e){}
        });
        var video=document.querySelector('video');
        var player=document.querySelector('.video-player,.art-video-player') ||
          (video ? (video.closest('[class*=player]')||video.parentElement) : null);
        if(player){
          // Player-only fullscreen: hide every ancestor sibling, pin player to viewport.
          var node=player;
          while(node && node!==document.body){
            var parent=node.parentElement;
            if(parent){
              for(var i=0;i<parent.children.length;i++){
                var sib=parent.children[i];
                if(sib!==node && sib.tagName!=='SCRIPT' && sib.tagName!=='STYLE')
                  sib.style.setProperty('display','none','important');
              }
            }
            node=parent;
          }
          player.style.setProperty('position','fixed','important');
          player.style.setProperty('left','0','important');
          player.style.setProperty('top','0','important');
          player.style.setProperty('width','100vw','important');
          player.style.setProperty('height','100vh','important');
          player.style.setProperty('z-index','2147483646','important');
          player.style.setProperty('background','#000','important');
          if(video){
            video.style.setProperty('width','100%','important');
            video.style.setProperty('height','100%','important');
          }
        }
        if(!video){
          var playBtn=document.querySelector('.art-state,.art-play,[class*=play-btn],[class*=playBtn]');
          if(playBtn) playBtn.click();
          return;
        }
        try{ video.muted=false; video.volume=1; var p=video.play(); if(p&&p.catch)p.catch(function(){}); }catch(e){}
      }catch(e){}
    }
    clean();
    if(!window.__idjWpWatch){
      window.__idjWpWatch=1;
      var n=0;
      var timer=setInterval(function(){ clean(); if(++n>120) clearInterval(timer); },500);
      try{
        var mo=new MutationObserver(function(){ clean(); });
        mo.observe(document.documentElement,{childList:true,subtree:true});
        setTimeout(function(){ try{mo.disconnect();}catch(e){} },60000);
      }catch(e){}
    }
    var v=document.querySelector('video');
    if(!v){
      var err=document.getElementById('player-error-overlay');
      if(err && getComputedStyle(err).display!=='none') return diag('error');
      return diag('none');
    }
    var err2=document.getElementById('player-error-overlay');
    if(err2 && getComputedStyle(err2).display!=='none' && v.paused) return diag('error');
    return diag(v.paused?'paused':'playing');
  }catch(e){ return diag('none'); }
})()
"""
