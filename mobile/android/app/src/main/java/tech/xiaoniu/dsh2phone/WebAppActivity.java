package tech.xiaoniu.dsh2phone;

import android.app.ActivityOptions;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.SystemBarStyle;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import javax.net.ssl.HttpsURLConnection;

/**
 * 全屏 WebView：不再渲染原生 Toolbar，页面占满状态栏以下区域；状态栏/导航栏颜色
 * 跟随 DSH 页面背景（读 computed style），图标明暗随背景亮度切换。
 *
 * 键盘：首屏自动聚焦的输入框会被短暂压制（clearFocus + JS focus guard），
 * 用户主动触摸后不再压制；IME insets 直接变成根布局底部 padding，弹出即让页面整体上移。
 */
public final class WebAppActivity extends AppCompatActivity {
    private static final String PAGE_BG_JS =
            "(function(){try{var b=document.body,c=b?getComputedStyle(b).backgroundColor:'';"
                    + "if(!c||c==='rgba(0, 0, 0, 0)'||c==='transparent'){var d=document.documentElement;"
                    + "c=d?getComputedStyle(d).backgroundColor:'';}return c||'';}catch(e){return '';}})()";
    private static final String THEME_SEND_JS =
            "(function(){"
                    + "if(window.__dsh2phoneHooksInstalled){try{window.__dsh2phoneThemeUpdate&&window.__dsh2phoneThemeUpdate();}catch(e){}return;}"
                    + "var bridge=window.Dsh2PhoneNative;if(!bridge)return;"
                    + "window.__dsh2phoneHooksInstalled=true;"
                    + "function opaque(c){return !!c&&c!=='transparent'&&c!=='rgba(0, 0, 0, 0)';}"
                    + "function at(x,y){try{var el=document.elementFromPoint(x,y);"
                    + "for(var i=0;el&&i<8;i++,el=el.parentElement){var c=getComputedStyle(el).backgroundColor;"
                    + "if(opaque(c))return c;}}catch(e){}return '';}"
                    + "function bg(){try{var c=at(innerWidth*0.5,6);if(!opaque(c))c=at(innerWidth*0.18,6);"
                    + "if(!opaque(c))c=at(innerWidth*0.82,6);if(!opaque(c))c=at(innerWidth*0.5,innerHeight*0.35);"
                    + "if(!opaque(c)){var b=document.body,d=document.documentElement;"
                    + "c=b?getComputedStyle(b).backgroundColor:'';"
                    + "if(!opaque(c))c=d?getComputedStyle(d).backgroundColor:'';}return c||'';}catch(e){return '';}}"
                    + "var last='';"
                    + "function update(){try{var c=bg();if(c&&c!==last){last=c;bridge.setPageBackground(c);}}catch(e){}}"
                    + "window.__dsh2phoneThemeUpdate=update;update();"
                    + "try{new MutationObserver(update).observe(document.documentElement,"
                    + "{attributes:true,subtree:true,attributeFilter:['style','class']});}catch(e){}"
                    + "var n=0,iv=setInterval(function(){update();if(++n>120)clearInterval(iv);},500);"
                    + "document.addEventListener('visibilitychange',update);"
                    + "window.addEventListener('hashchange',update);window.addEventListener('popstate',update);"
                    + "function hide(){try{bridge.hideKeyboard();}catch(e){}}"
                    + "document.addEventListener('keydown',function(e){"
                    + "if(e.key!=='Enter'||e.shiftKey||e.altKey||e.isComposing)return;"
                    // 有些 WebView/IME 组合下 Enter 的 event.target 是 body，activeElement
                    // 也不可靠；用“键盘弹出时按 Enter 即视为发送/提交”来收键盘。
                    + "setTimeout(hide,50);"
                    + "},true);"
                    + "document.addEventListener('submit',function(){setTimeout(hide,60);},true);"
                    + "document.addEventListener('click',function(e){var el=e.target;"
                    // 短按（非输入框）即视为离开输入态：发送按钮、工具栏、空白处都收键盘；
                    // 长按选择/滑动不会触发 click。点输入框本身不隐藏。
                    + "try{var te=e.target;var editable=te&&(te.tagName==='INPUT'||te.tagName==='TEXTAREA'||te.isContentEditable);"
                    // 按钮/菜单触发器的 click 不能收键盘，否则弹出层会因 WebView 失焦/IME 收起而闪退。
                    + "var action=te&&te.closest&&te.closest('button,a,[role=\"button\"],[role=\"menuitem\"],[aria-haspopup=\"true\"]');"
                    + "if(!editable&&!action)setTimeout(hide,80);}catch(_){ }"
                    + "for(var i=0;el&&i<6;i++,el=el.parentElement){var label='';"
                    + "try{label=((el.getAttribute&&(el.getAttribute('aria-label')||'')||'')"
                    + "+' '+(el.getAttribute&&(el.getAttribute('title')||'')||'')"
                    + "+' '+(el.textContent||'')).trim().slice(0,80);}catch(_){ }"
                    + "if(label&&/发送|send|提交/i.test(label)"
                    + "&&(el.tagName==='BUTTON'||el.getAttribute('role')==='button'||el.tagName==='A'))"
                    + "{setTimeout(hide,120);break;}}}"
                    + ",true);"
                    + "})()";

    private static final String FOCUS_GUARD_JS =
            "(function(){if(window.__dsh2phoneFocusGuard)return;window.__dsh2phoneFocusGuard=true;"
                    + "var a=document.activeElement;"
                    + "if(a&&(a.tagName==='INPUT'||a.tagName==='TEXTAREA'||a.isContentEditable)){try{a.blur();}catch(_){}}"
                    + "var unlocked=false,iv=null;"
                    + "function unlock(){unlocked=true;if(iv){clearInterval(iv);iv=null;}"
                    + "document.removeEventListener('touchstart',unlock,true);"
                    + "document.removeEventListener('mousedown',unlock,true);}"
                    + "document.addEventListener('touchstart',unlock,true);"
                    + "document.addEventListener('mousedown',unlock,true);"
                    + "document.addEventListener('focusin',function(e){if(unlocked)return;var t=e.target;"
                    + "if(t&&(t.tagName==='INPUT'||t.tagName==='TEXTAREA'||t.isContentEditable)){"
                    + "setTimeout(function(){try{t.blur();}catch(_){}},0);}},true);"
                    // 有些 WebView 的 autofocus 发生在 focusin 监听安装之后且不触发事件，
                    // 前 4 秒再低频兜底清除焦点；用户一触摸就解锁，不会干扰输入。
                    + "iv=setInterval(function(){if(unlocked){clearInterval(iv);iv=null;return;}"
                    + "var a=document.activeElement;if(a&&(a.tagName==='INPUT'||a.tagName==='TEXTAREA'||a.isContentEditable)){"
                    + "try{a.blur();}catch(_){}}},150);"
                    + "setTimeout(function(){clearInterval(iv);},4000);})()";

    private PairStore store;
    private Pairing pairing;

    private FrameLayout webRoot;
    private PullRefreshLayout pullRefresh;
    private WebView webView;
    private ProgressBar progress;
    private MaterialCardView banner;
    private TextView bannerText;
    private MaterialButton bannerAction;
    /** 横幅的「哪次导航弹的」记账：页面加载成功后自动收起上一次导航留下的旧横幅。 */
    private final BannerLifetime bannerLifetime = new BannerLifetime();
    private View loadingView;
    private TextView loadingTitle;
    private TextView loadingHint;
    private MaterialButton loadingRetry;
    private StaticCache staticCache;
    private final Semaphore cacheFetchPermits = new Semaphore(3);
    private static final int MAX_CACHE_ENTRY_BYTES = 16 * 1024 * 1024;

    /** 页面是否已经真正绘制过；用于 onResume 后检查 WebView 是否白屏。 */
    private boolean pageCommitted;
    /** 最近一次主文档加载是否失败（网络错误 / 4xx / 5xx / 认证错误页）。 */
    private boolean pageFailed;
    /** 上一次前台之后是否进过后台或别的 Activity：用来区分「首次进入」和「再次进入」。 */
    private boolean resumedPaused;
    private long blankCheckToken;
    private long lastBlankReloadAt;
    private static final long LOADING_TIMEOUT_MS = 10_000;

    /** 正在等页面回话（关浮层），避免连按返回键连续关掉多层。 */
    private boolean backPending;
    private final Runnable backTimeout = () -> {
        if (!backPending) return;
        backPending = false;
        backFallback();
    };

    /**
     * 返回键在页面侧的处理：DSH 的 Web GUI 是单路由 + 浮层，**不写 URL 历史**
     * （前端没有 pushState/replaceState，所以 WebView 的 canGoBack() 恒为 false），
     * 「后退」在语义上就是「关掉最上面那层浮层」。
     *
     * 选择器沿用 DSH 前端自己的浮层契约（`[role=dialog][aria-modal=true]` / `[role=menu]`，
     * 见其 modal 栈实现），插件的配对弹窗同样是 `role=dialog aria-modal=true`。
     * 关闭方式也沿用 DSH 的 Escape 约定：向最上层可见浮层派发一个冒泡的 Escape
     * keydown，浏览器事件会冒泡到 document 上的 keydown 监听（DSH 与插件都按这个关）。
     *
     * 返回 true 表示已接管；没有浮层、或同一个浮层连续两次还在（它不认 Escape）
     * 就返回 false，让原生继续走网页历史 / 回主页，避免返回键被卡住。
     */
    private static final String BACK_DISMISS_JS =
            "(function(){try{"
                    + "var sel='[role=dialog][aria-modal=true],[role=alertdialog],[role=menu]';"
                    + "var nodes=document.querySelectorAll(sel),target=null;"
                    + "for(var i=nodes.length-1;i>=0;i--){var el=nodes[i];"
                    + "var r=el.getBoundingClientRect();if(r.width<=0||r.height<=0)continue;"
                    + "var cs=getComputedStyle(el);"
                    + "if(cs.visibility==='hidden'||cs.display==='none')continue;"
                    + "var op=parseFloat(cs.opacity);if(!isNaN(op)&&op<=0.01)continue;"
                    + "target=el;break;}"
                    + "if(!target)return false;"
                    + "var id=(target.getAttribute('role')||'')+'|'+String(target.className||'').slice(0,80);"
                    + "var st=window.__dsh2phoneBack||(window.__dsh2phoneBack={});"
                    + "var now=Date.now();"
                    + "if(st.id===id&&now-(st.at||0)<2500)return false;"
                    + "st.id=id;st.at=now;"
                    + "target.dispatchEvent(new KeyboardEvent('keydown',"
                    + "{key:'Escape',code:'Escape',keyCode:27,which:27,bubbles:true,cancelable:true}));"
                    + "return true;"
                    + "}catch(e){return false;}})()";

    private String entryUrl;
    /** 本次会话实际使用的 origin：直连成功时是 https://ip:port，否则与 pairing.origin 相同。 */
    private String activeOrigin;
    /** 局域网直连入口（null = 未启用 / 已回落公网）。 */
    private String directOrigin;
    private String directFp;
    /**
     * 最近一次真正发起的导航地址。导航失败时 {@code WebView.getUrl()} 仍返回旧文档地址，
     * 用它判断“现在停在哪条链路上”会判错——回落失败后会把重试一直导向死掉的直连地址。
     */
    private String lastNavigatedUrl;
    /** 最近一次导航是不是走局域网直连；失败时据此决定「回落公网」还是「公网也挂了」。 */
    private boolean lastEntryDirect;
    /** 入口决策代号：每次决策递增，异步探活回来时代号对不上就直接丢弃。 */
    private int entryGeneration;
    /** 默认网络变化回调；Wi-Fi ↔ 蜂窝切换后立刻重试/回落，不用干等 15 秒退避。 */
    private ConnectivityManager.NetworkCallback networkCallback;
    private final Runnable networkRecheck = this::onDefaultNetworkChanged;
    private boolean activityResumed;
    private boolean networkChangedWhilePaused;
    private String lastNetworkLog = "";
    /** 失败后的自动重试排程与退避（纯逻辑，见 EntryPolicy）。 */
    private final EntryPolicy entryPolicy = new EntryPolicy();
    /** 再次进入时探活渲染进程的超时；不回话就重建 Activity（新的 WebView = 新的渲染进程）。 */
    private static final long RENDERER_PROBE_TIMEOUT_MS = 2500;
    /** 两次重建的最小间隔：渲染进程刚挂时别连续重建，避免闪屏循环。 */
    private static final long RENDERER_RECOVERY_GAP_MS = 30_000;
    private int rendererProbeToken;
    private long lastRendererRecoveryAt;
    /**
     * 刚回落到公网后的「粘住公网」截止时间：这段时间内自动决策只看公网，避免
     * 「直连边缘能连通但 DSH 自己没起来」时在直连/公网之间来回弹。
     */
    private long publicUntil;

    /** 加载门槛：直连页 10 秒还没 commit 就按入口失败处理，而不是给一个只会重载死地址的按钮。 */
    private final Runnable loadingTimeout = () -> {
        if (loadingView == null || loadingView.getVisibility() != View.VISIBLE) return;
        if (lastEntryDirect && !pageCommitted) {
            AppLog.w("web", "加载超时 10s（直连页未 commit），按入口失败处理");
            onEntryFailed(R.string.web_lan_fallback);
            return;
        }
        AppLog.w("web", "加载超时 10s（" + lastNavigatedUrl + "）");
        loadingHint.setText(R.string.web_loading_slow);
        loadingRetry.setVisibility(View.VISIBLE);
    };

    /** 公网入口也失败后的自动重试（退避见 EntryPolicy）：页面真失败、Activity 还在前台才跑。 */
    private final Runnable entryRetryTick = () -> {
        if (webView == null || isFinishing() || isDestroyed()) return;
        if (!pageFailed) return;
        entryPolicy.onRetryAttempt(android.os.SystemClock.elapsedRealtime());
        enterDsh("auto-retry");
    };

    /** 直连看门狗：直连页加载后每隔几秒探一次边缘，连不上就回落公网（见 LanWatchdog）。 */
    private static final long LAN_WATCH_INTERVAL_MS = 4000;
    private static final int LAN_WATCH_TIMEOUT_MS = 2500;
    private final LanWatchdog lanWatchdog = new LanWatchdog();
    private final Runnable lanWatchTick = () -> probeLanOnce(false);
    private boolean lanWatchRunning;
    /** 一次探活还没回来时网络又变了：记下「这次要快速判死」，等结果回来一起处理。 */
    private boolean lanProbeInFlight;
    private boolean lanProbeFailFast;
    /** 开始/停止看守时递增；旧探活的回调晚到也不会影响新一轮。 */
    private int lanGeneration;
    /** 本次加载是否允许局域网直连；设置页切换后由 onResume 处理。 */
    private boolean lanDirectEnabledAtLoad;
    private boolean sslDialogShown;
    private boolean externalDialogShown;
    private boolean userTouchedPage;
    private ValueCallback<Uri[]> fileCallback;
    private ActivityResultLauncher<Intent> fileChooser;
    private final ExecutorService lanExecutor = Executors.newSingleThreadExecutor();

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable suppressKeyboard = this::doSuppressKeyboard;
    private final long createdAt = android.os.SystemClock.elapsedRealtime();

    /**
     * 仅 debug：把页面真实传输量/缓存命中数打到 logcat（`adb logcat -s Dsh2PhonePerf`）。
     * 用来区分冷启动是带宽（transferKb 大）还是执行（transferKb 小但耗时长）。
     */
    private static final String PERF_JS =
            "(function(){try{"
                    + "var n=performance.getEntriesByType('navigation')[0]||{};"
                    + "var p=performance.getEntriesByType('paint'),fcp=0;"
                    + "for(var i=0;i<p.length;i++){if(p[i].name==='first-contentful-paint')fcp=Math.round(p[i].startTime);}"
                    + "var rs=performance.getEntriesByType('resource'),tr=0,de=0,ca=0;"
                    + "for(var j=0;j<rs.length;j++){var r=rs[j];tr+=r.transferSize||0;de+=r.decodedBodySize||0;"
                    + "if(!r.transferSize&&r.decodedBodySize)ca++;}"
                    + "return JSON.stringify({now:Math.round(performance.now()),fcp:fcp,"
                    + "dcl:Math.round(n.domContentLoadedEventEnd||0),load:Math.round(n.loadEventEnd||0),"
                    + "req:rs.length,transferKb:Math.round(tr/1024),decodedKb:Math.round(de/1024),cached:ca});"
                    + "}catch(e){return 'ERR '+e;}})()";

    private void logPerf(String phase) {
        if (!isDebugBuild() || webView == null) return;
        long elapsed = android.os.SystemClock.elapsedRealtime() - createdAt;
        webView.evaluateJavascript(PERF_JS, value ->
                android.util.Log.d("Dsh2PhonePerf", phase + " +" + elapsed + "ms " + value));
    }

    /** 页面 commit 之前盖一层品牌加载态：不露白屏，超时后给重试入口。 */
    private void showLoading() {
        if (loadingView == null) return;
        loadingView.setVisibility(View.VISIBLE);
        loadingTitle.setText(R.string.web_loading);
        loadingHint.setText(R.string.web_loading_hint);
        loadingRetry.setVisibility(View.GONE);
        uiHandler.removeCallbacks(loadingTimeout);
        uiHandler.postDelayed(loadingTimeout, LOADING_TIMEOUT_MS);
    }

    private void hideLoading() {
        if (loadingView == null) return;
        loadingView.setVisibility(View.GONE);
        uiHandler.removeCallbacks(loadingTimeout);
    }

    /**
     * 从后台回到前台时，WebView 偶尔会保留一个空白 surface（页面还在、API/WS 也正常），
     * 这里在 resume 后探测一次 body 文本；空的话重载一次。15 秒内最多重载一次，避免循环。
     */
    private void checkBlankPage() {
        if (webView == null) return;
        final long token = ++blankCheckToken;
        final boolean[] answered = {false};
        webView.evaluateJavascript(
                "(function(){try{var b=document.body;"
                        + "return (b?b.innerText.trim().length:0)+'|'+(document.readyState||'');"
                        + "}catch(e){return '0|error';}})()",
                value -> {
                    answered[0] = true;
                    if (token != blankCheckToken || webView == null) return;
                    String raw = value == null ? "" : value.replace("\"", "");
                    int length = 0;
                    try {
                        length = Integer.parseInt(raw.split("\\|")[0]);
                    } catch (Exception ignored) {
                        // 解析失败按空页面处理。
                    }
                    if (length < 10) reloadIfBlank();
                });
        // renderer 已经卡死时 evaluateJavascript 不会回调，用超时兜底。
        uiHandler.postDelayed(() -> {
            if (token == blankCheckToken && !answered[0] && pageCommitted) reloadIfBlank();
        }, 2500);
    }

    private void reloadIfBlank() {
        if (webView == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastBlankReloadAt < 15_000) return;
        lastBlankReloadAt = now;
        pageCommitted = false;
        showLoading();
        webView.reload();
    }

    /**
     * 重新加载网页：下拉刷新、错误横幅的「重试」、加载超时的「重试」都走这里。
     *
     * 页面是**失败态**时必须重新做一次入口决策（{@link #enterDsh}），而不是重载当前地址：
     * 失败页可能停在已经死掉的直连地址上，reload 只会把这个死地址再撞一遍，永远回不到公网。
     * 页面健康时仍然走轻量的 reload，下拉刷新不该多一次直连探活的开销。
     */
    private void reloadPage() {
        if (webView == null) return;
        pullRefresh.finishRefresh();
        hideBanner();
        if (pageFailed) {
            enterDsh("reload-failed");
            return;
        }
        pageCommitted = false;
        showLoading();
        String current = webView.getUrl();
        if (current != null && (current.startsWith("http://") || current.startsWith("https://"))) {
            // 用 reload() 而不是 loadUrl(current)：不写 URL 历史，返回键语义不变。
            // （多一条历史记录会让「返回主页」先回到这一页，看起来像返回键失灵。）
            webView.reload();
            return;
        }
        if (entryUrl != null) {
            webView.loadUrl(entryUrl);
            return;
        }
        webView.reload();
    }

    /**
     * 下拉刷新前的探测：手指下面这块内容还能不能往上滚。
     *
     * DSH 的会话列表是内层 div 滚动，WebView 自己的 scrollY 恒为 0，只能问页面。用
     * elementFromPoint 从手指位置往外找第一个可滚动容器：它已经在顶部才允许下拉刷新，
     * 否则这次手势还给页面正常滚动。坐标按页面自己的 devicePixelRatio 换算（不按系统
     * density，避免 WebView 缩放/不同 DPR 下探测点落到别处）。
     *
     * 可编辑元素（input/textarea/select/contenteditable）上起手一律拒绝：那是在输入框/
     * 搜索框里拖拽，不是要刷新页面。
     *
     * 页面不回话（渲染进程卡死）时一律保守处理：只有处在失败/未完成状态才放行——
     * 那种时候下拉刷新是用户唯一的出路；正常页面宁可少一个手势，也不能把滚动抢成刷新。
     */
    private void probeCanPull(float contentX, float contentY, PullRefreshLayout.Callback callback) {
        if (webView == null) {
            callback.onResult(false);
            return;
        }
        int x = Math.round(contentX);
        int y = Math.round(contentY);
        String js = "(function(){try{"
                + "var dpr=window.devicePixelRatio||1;"
                + "var el=document.elementFromPoint(" + x + "/dpr," + y + "/dpr);"
                + "if(!el)return 'unknown';"
                + "while(el&&el!==document.body&&el!==document.documentElement){"
                + "var tag=(el.tagName||'').toLowerCase();"
                + "if(tag==='input'||tag==='textarea'||tag==='select'||el.isContentEditable)"
                + "return 'input';"
                + "var oy=getComputedStyle(el).overflowY;"
                + "if((oy==='auto'||oy==='scroll'||oy==='overlay')"
                + "&&el.scrollHeight>el.clientHeight+2){"
                + "return el.scrollTop<=1?'top':'scrolled';}"
                + "el=el.parentElement;}"
                + "var se=document.scrollingElement||document.documentElement;"
                + "return (se&&se.scrollTop>1)?'scrolled':'top';"
                + "}catch(e){return 'unknown';}})()";
        final boolean[] answered = {false};
        final Runnable fallback = () -> {
            if (answered[0]) return;
            answered[0] = true;
            callback.onResult(isPageBroken());
        };
        uiHandler.postDelayed(fallback, 250);
        webView.evaluateJavascript(js, value -> {
            uiHandler.removeCallbacks(fallback);
            if (answered[0]) return;
            answered[0] = true;
            String state = value == null ? "" : value.replace("\"", "").trim();
            if ("top".equals(state)) {
                callback.onResult(true);
            } else if ("scrolled".equals(state) || "input".equals(state)) {
                callback.onResult(false);
            } else {
                callback.onResult(isPageBroken());
            }
        });
    }

    /** 页面是否处在「已经坏了」的状态：加载失败、还没绘制出来、或者正显示错误横幅。 */
    private boolean isPageBroken() {
        return pageFailed || !pageCommitted || (banner != null && banner.getVisibility() == View.VISIBLE);
    }

    private final class NativeBridge {
        @JavascriptInterface
        public void setPageBackground(String color) {
            runOnUiThread(() -> {
                Integer parsed = parseCssColor(color);
                if (parsed != null) applyBarColors(parsed);
            });
        }

        @JavascriptInterface
        public void hideKeyboard() {
            runOnUiThread(() -> {
                if (webView == null) return;
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(webView.getWindowToken(), 0);
            });
        }
    }

    public static Intent intent(Context context) {
        // 已存在 WebView 时把它提到前台，不重建 Activity，也不重新加载 DSH。
        return new Intent(context, WebAppActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // AndroidX 官方 edge-to-edge：系统栏透明，内容自己画到状态栏/导航栏后面。
        EdgeToEdge.enable(this,
                SystemBarStyle.dark(Color.TRANSPARENT),
                SystemBarStyle.dark(Color.TRANSPARENT));
        setContentView(R.layout.activity_web);
        AppLog.init(this);
        AppLog.i("app", "WebApp 启动 " + AppIdentity.userAgent(this));
        store = new PairStore(this);
        staticCache = new StaticCache(this);
        pairing = store.load();
        if (pairing == null) {
            finish();
            return;
        }

        webRoot = findViewById(R.id.webRoot);
        progress = findViewById(R.id.progress);
        banner = findViewById(R.id.banner);
        bannerText = findViewById(R.id.bannerText);
        bannerAction = findViewById(R.id.bannerAction);
        pullRefresh = findViewById(R.id.pullRefresh);
        webView = findViewById(R.id.webView);
        loadingView = findViewById(R.id.loadingView);
        loadingTitle = findViewById(R.id.loadingTitle);
        loadingHint = findViewById(R.id.loadingHint);
        loadingRetry = findViewById(R.id.loadingRetry);
        loadingRetry.setOnClickListener(v -> reloadPage());
        // 下拉重新加载：错误页/卡死的页面也能用（不依赖页面自己的 JS 是否还能跑）。
        pullRefresh.setOnRefreshListener(this::reloadPage);
        pullRefresh.setProbe(this::probeCanPull);
        pullRefresh.setPullEnabled(AppPrefs.pullRefreshEnabled(this));

        applyInsets();
        applyFallbackBars();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                handleBack();
            }
        });

        fileChooser = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            ValueCallback<Uri[]> callback = fileCallback;
            fileCallback = null;
            if (callback == null) return;
            Uri[] uris = null;
            if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                Intent data = result.getData();
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    uris = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        uris[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    uris = new Uri[]{data.getData()};
                }
            }
            final Uri[] picked = uris;
            if (picked == null || !AppPrefs.shrinkUploads(this)) {
                callback.onReceiveValue(picked);
                return;
            }
            // 压缩在后台线程做：选图后最多多等几百毫秒，但上传和后续预览都小一个数量级。
            // ImageShrinker 内部有任何异常都返回 null，这里逐个回退原 Uri，绝不让上传失败。
            new Thread(() -> {
                Uri[] out = new Uri[picked.length];
                for (int i = 0; i < picked.length; i++) {
                    Uri shrunk = null;
                    try {
                        shrunk = ImageShrinker.shrinkForUpload(this, picked[i]);
                    } catch (Throwable ignored) {
                        // 回退原图。
                    }
                    out[i] = shrunk != null ? shrunk : picked[i];
                }
                final Uri[] compressed = out;
                runOnUiThread(() -> callback.onReceiveValue(compressed));
            }, "dsh2phone-shrink").start();
        });

        configureWebView();
        registerNetworkWatch();
        webView.setOnTouchListener((v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_DOWN) userTouchedPage = true;
            return false;
        });
        activeOrigin = pairing.origin;
        injectCookies();
        entryUrl = pairing.entryUrl();
        lanDirectEnabledAtLoad = AppPrefs.lanDirectEnabled(this);
        // 每次进入都重新做一次入口决策：直连探活命中就直连，否则公网。
        // 复用 Activity 时不再「只 reload 当前地址」——那会把实例永久钉在某个入口上。
        enterDsh("create");
    }

    /**
     * 入口决策（后台）：缓存地址快探与 relay 查询并行，命中即用直连 origin 进入。
     * 电脑端不在同一局域网时只有一次公网查询的开销（通常一次 RTT，响应 {"lan":null}）。
     *
     * 所有「重新进入」路径都收敛到这里：创建、失败重试、横幅重试、设置切换、自动退避重试。
     * 以前只有创建和横幅「重试」会重新决策，其余路径只会 reload 当前地址，于是页面一旦
     * 失败就再也换不了链路（失败页可能正停在死掉的直连地址上），只能强杀 App。
     */
    private void enterDsh(String reason) {
        if (webView == null || pairing == null) return;
        final int generation = ++entryGeneration;
        pageFailed = false;
        pageCommitted = false;
        progress.setVisibility(View.VISIBLE);
        showLoading();
        // 用户主动点「重试」/ 手动改设置时不受「粘住公网」限制：那时他多半是刚走回家、
        // 想立刻回到局域网直连。自动重试才需要这段时间，避免直连/公网来回弹。
        // 再次进入、手点重试、改设置都是用户明确动作：不受「粘住公网」限制，回了家就该
        // 立刻再探一次局域网。只有自动重试需要粘滞，避免直连/公网来回弹。
        boolean manual = "banner-retry".equals(reason) || "setting-on".equals(reason)
                || "reenter".equals(reason);
        boolean directAllowed = EntryPolicy.directAllowed(
                android.os.SystemClock.elapsedRealtime(), publicUntil,
                lanDirectEnabledAtLoad && AppPrefs.lanDirectEnabled(this), manual);
        AppLog.i("entry", "决策 " + reason + " 允许直连=" + directAllowed
                + " 粘滞至=" + publicUntil + " 生成=" + generation);
        if (!directAllowed) {
            if (isDebugBuild()) {
                android.util.Log.d("Dsh2PhoneWeb", "entry " + reason + ": public only");
            }
            usePublicEntry();
            loadEntry(entryUrl, reason);
            return;
        }
        final Pairing current = pairing;
        final String cachedOrigin = store.lanOrigin();
        final String cachedFp = store.lanFp();
        lanExecutor.execute(() -> {
            LanDirect.Direct direct = null;
            Throwable resolveError = null;
            try {
                direct = LanDirect.resolve(current, cachedOrigin, cachedFp, 500, 800, 2500);
            } catch (Throwable t) {
                resolveError = t;
            }
            final LanDirect.Direct result = direct;
            final Throwable capturedError = resolveError;
            runOnUiThread(() -> {
                // 这一轮决策已经被更新的一轮取代（用户又点了重试 / 已回落 / 进了设置）：丢弃。
                if (generation != entryGeneration) return;
                if (isFinishing() || isDestroyed() || webView == null) return;
                if (capturedError != null && isDebugBuild()) {
                    android.util.Log.d("Dsh2PhoneWeb", "lan resolve failed: " + capturedError);
                }
                AppLog.i("lan", "直连探活结果=" + (result != null ? result.origin : "无")
                        + " 缓存地址=" + (cachedOrigin == null ? "无" : cachedOrigin)
                        + (capturedError == null ? "" : " 错误=" + capturedError));
                if (result != null) useDirectEntry(result);
                else usePublicEntry();
                android.util.Log.d("Dsh2PhonePerf", "loadUrl +"
                        + (android.os.SystemClock.elapsedRealtime() - createdAt)
                        + "ms direct=" + (result != null));
                loadEntry(entryUrl, reason);
            });
        });
    }

    /** 切到局域网直连入口：cookie 与证书指纹都按直连 origin 重装。 */
    private void useDirectEntry(LanDirect.Direct direct) {
        directOrigin = direct.origin;
        directFp = direct.fp;
        activeOrigin = direct.origin;
        // 直连边缘的根就是 DSH 根（没有 /dsh/ 前缀），入口固定为 "/"。
        entryUrl = direct.origin + "/";
        store.saveLanDirect(direct.origin, direct.fp);
        injectCookies();
        if (isDebugBuild()) {
            android.util.Log.d("Dsh2PhoneWeb", "lan direct enabled: " + direct.origin);
        }
    }

    /** 切回公网中继入口。 */
    private void usePublicEntry() {
        directOrigin = null;
        directFp = null;
        activeOrigin = pairing.origin;
        entryUrl = pairing.entryUrl();
        injectCookies();
    }

    /**
     * 真正发起一次主框架导航，并记下这次走的是哪条链路。
     *
     * 失败判定不能看 {@code getUrl()}：导航失败时它返回的仍是旧文档地址，于是「回落后公网
     * 没起来」会被误判成「还在直连/已经不在直连」，重试也就一直打在那个死地址上。所以入口
     * 类型在发起导航这一刻就记进 {@link #lastEntryDirect}，由所有失败回调共享。
     */
    private void loadEntry(String url, String reason) {
        if (webView == null || url == null) return;
        lastNavigatedUrl = url;
        lastEntryDirect = directOrigin != null;
        if (lastEntryDirect) startLanWatch();
        else stopLanWatch();
        AppLog.i("entry", "导航 " + reason + " 直连=" + lastEntryDirect + " → " + url);
        if (isDebugBuild()) {
            android.util.Log.d("Dsh2PhoneWeb", "entry " + reason + " direct=" + lastEntryDirect + " " + url);
        }
        webView.loadUrl(url);
    }

    /**
     * 主框架没起来的统一出口：网络错误 / 4xx-5xx / 10 秒未 commit / 看门狗判死 / 指纹不符。
     *
     * 直连入口失败 → 立刻回落公网（必须的降级，不受退避限制）；
     * 公网入口也失败 → 弹可点的错误横幅 + 按 15/30/60 秒退避自动重新决策。
     *
     * 以前只有 onReceivedError 会回落，而且「每会话只回落一次」：回落失败后 directOrigin
     * 已被清空，此后任何失败都只弹横幅，页面卡在死地址上再也回不去，只能强杀 App。
     */
    private void onEntryFailed(int messageRes) {
        pageFailed = true;
        stopLanWatch();
        hideLoading();
        AppLog.w("entry", "入口失败 直连=" + lastEntryDirect + " 地址=" + lastNavigatedUrl);
        if (isDebugBuild()) {
            android.util.Log.d("Dsh2PhoneWeb", "entry failed direct=" + lastEntryDirect
                    + " url=" + lastNavigatedUrl);
        }
        if (lastEntryDirect) {
            fallBackToPublic();
            return;
        }
        scheduleEntryRetry();
        showBanner(messageRes, R.string.web_retry, true, () -> enterDsh("banner-retry"));
    }

    /** 直连入口失败：重做一次公网入口决策并导航；横幅在公网页加载成功后自动收起。 */
    private void fallBackToPublic() {
        if (webView == null || pairing == null) return;
        if (isFinishing() || isDestroyed()) return;
        ++entryGeneration; // 作废仍在跑的直连决策，避免它回来又把入口改回直连
        stopLanWatch();
        // 一分钟内不再主动回直连：直连边缘通、但 DSH 自己没起来时，探活会一直命中，
        // 落点却仍然是 502，来回弹只会让页面更久打不开。
        publicUntil = EntryPolicy.stickPublic(android.os.SystemClock.elapsedRealtime());
        AppLog.w("entry", "直连不可用，回落公网（粘滞 60s）");
        usePublicEntry();
        showBanner(R.string.web_lan_fallback, R.string.web_retry, false, () -> enterDsh("banner-retry"));
        pageCommitted = false;
        showLoading();
        loadEntry(entryUrl, "lan-fallback");
    }

    /** 排一次退避自动重试；退避间隔由 {@link EntryPolicy} 决定。 */
    private void scheduleEntryRetry() {
        uiHandler.removeCallbacks(entryRetryTick);
        long delay = entryPolicy.onFailure(android.os.SystemClock.elapsedRealtime());
        uiHandler.postDelayed(entryRetryTick, Math.max(0, delay));
    }

    /** 一次入口真正加载成功：清掉退避状态，下次失败重新从 15 秒起算。 */
    private void onEntrySucceeded() {
        if (pageFailed) return;
        uiHandler.removeCallbacks(entryRetryTick);
        entryPolicy.onSuccess();
        AppLog.i("entry", "入口成功 直连=" + lastEntryDirect + " 地址=" + lastNavigatedUrl);
        maybeUploadLogs();
    }

    /**
     * 页面正常起来后顺手把日志补传到电脑。
     *
     * 放在「成功之后」而不是失败当场：手机连不上电脑时日志根本传不出去，只能先留在本地，
     * 等链路恢复了再补齐——这也正好覆盖「用户杀进程重开、然后才连上」的那种故障。
     */
    private void maybeUploadLogs() {
        if (!AppLogUploader.dueForAutoUpload(this)) return;
        final Pairing current = pairing;
        final String origin = activeOrigin;
        final boolean direct = directOrigin != null;
        final String fp = direct ? directFp : null;
        final Context app = getApplicationContext();
        new Thread(() -> {
            AppLogUploader.Result result = AppLogUploader.upload(app, current, origin, direct, fp);
            if (!result.ok) AppLog.w("upload", "自动上传失败：" + result.error);
        }, "dsh2phone-applog").start();
    }

    /** 直连页加载完成后开始看守：中途离开 Wi-Fi 时页面只会对死地址重试，靠这里回落公网。 */
    private void startLanWatch() {
        if (directOrigin == null) return;
        lanGeneration++;
        lanProbeInFlight = false;
        lanProbeFailFast = false;
        lanWatchdog.reset();
        lanWatchRunning = true;
        uiHandler.removeCallbacks(lanWatchTick);
        uiHandler.postDelayed(lanWatchTick, LAN_WATCH_INTERVAL_MS);
    }

    private void stopLanWatch() {
        lanWatchRunning = false;
        lanGeneration++;
        lanProbeInFlight = false;
        lanProbeFailFast = false;
        uiHandler.removeCallbacks(lanWatchTick);
    }

    /**
     * 一次异步探活；连续 {@link LanWatchdog#DEFAULT_THRESHOLD} 次失败即回落公网。
     *
     * @param failFast 网络刚切到非局域网传输（蜂窝）时，一次失败就不用再等满三次
     */
    private void probeLanOnce(boolean failFast) {
        if (!lanWatchRunning || directOrigin == null || isFinishing() || isDestroyed()) return;
        if (lanProbeInFlight) {
            if (failFast) lanProbeFailFast = true;
            return;
        }
        lanProbeInFlight = true;
        lanProbeFailFast = failFast;
        final int generation = lanGeneration;
        final String origin = directOrigin;
        final String fp = directFp;
        lanExecutor.execute(() -> {
            boolean reachable = false;
            try {
                reachable = LanDirect.probe(origin, fp, LAN_WATCH_TIMEOUT_MS);
            } catch (Throwable ignored) {
                // probe 内部已经吞异常，这里只是兜底。
            }
            final boolean alive = reachable;
            uiHandler.post(() -> {
                // 一轮看守已经被停止/重启：旧结果作废，别让它判死新会话。
                if (generation != lanGeneration) return;
                boolean failNow = lanProbeFailFast;
                lanProbeInFlight = false;
                lanProbeFailFast = false;
                if (!lanWatchRunning || directOrigin == null) return;
                if (lanWatchdog.record(alive) || (failNow && !alive)) {
                    if (isDebugBuild()) {
                        android.util.Log.d("Dsh2PhoneWeb", "lan watchdog: direct origin unreachable, fallback");
                    }
                    AppLog.w("lan", "看门狗判定直连不可达（" + origin + "），回落公网");
                    onEntryFailed(R.string.web_lan_fallback);
                    return;
                }
                uiHandler.postDelayed(lanWatchTick, LAN_WATCH_INTERVAL_MS);
            });
        });
    }

    private boolean isDirectUrl(String url) {
        if (directOrigin == null || url == null) return false;
        Uri uri = Uri.parse(url);
        Uri direct = Uri.parse(directOrigin);
        if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
        if (!uri.getHost().equalsIgnoreCase(direct.getHost())) return false;
        return effectivePort(uri) == effectivePort(direct);
    }

    /** 直连路径 → 公网等价地址（entryPath 就是公网链路的挂载前缀，如 /dsh/）。 */
    private String toPublicUrl(Uri uri) {
        String prefix = "";
        if (pairing.entryPath != null && !pairing.entryPath.equals("/")) {
            prefix = pairing.entryPath.endsWith("/")
                    ? pairing.entryPath.substring(0, pairing.entryPath.length() - 1)
                    : pairing.entryPath;
        }
        String path = uri.getPath() == null ? "/" : uri.getPath();
        String query = uri.getEncodedQuery() == null ? "" : "?" + uri.getEncodedQuery();
        return pairing.origin + prefix + path + query;
    }

    private void applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(webRoot, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            Insets cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            // IME 弹出时立即缩 WebView，不等输入内容变化；左右也避开刘海/侧边导航栏。
            v.setPadding(
                    Math.max(bars.left, cut.left),
                    Math.max(bars.top, cut.top),
                    Math.max(bars.right, cut.right),
                    Math.max(bars.bottom, ime.bottom));
            return insets;
        });
        ViewCompat.requestApplyInsets(webRoot);
    }

    private void applyFallbackBars() {
        // 深色兜底：即使页面 bridge 还没返回，也不会出现白底白图标。
        applyBarColors(Color.rgb(10, 20, 32));
    }

    private int lastBarColor = Color.TRANSPARENT;

    private void applyBarColors(int color) {
        // 接近纯黑的颜色在部分 Android/SystemUI 上会被“对比度保护”抬成白色；
        // 深色页面统一用 #333，既保持深色观感，又不会被系统强行变白。
        int bar = ColorUtils.calculateLuminance(color) < 0.05f
                ? Color.rgb(51, 51, 51)
                : color;
        lastBarColor = bar;
        // 官方 edge-to-edge 做法：系统栏保持透明，根布局铺到系统栏下方，
        // 由视图背景提供颜色；不再依赖 setStatusBarColor（API 35 起已弱化）。
        if (webRoot != null) webRoot.setBackgroundColor(bar);
        boolean lightIcons = ColorUtils.calculateLuminance(bar) > 0.5;
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (controller != null) {
            controller.setAppearanceLightStatusBars(lightIcons);
            controller.setAppearanceLightNavigationBars(lightIcons);
        }
    }

    private static Integer parseCssColor(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.isEmpty() || "null".equalsIgnoreCase(s) || "transparent".equalsIgnoreCase(s)) return null;
        if (s.startsWith("#")) {
            try {
                return Color.parseColor(s);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        Matcher m = Pattern.compile(
                "rgba?\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)(?:\\s*,\\s*([0-9.]+))?\\s*\\)")
                .matcher(s);
        if (!m.find()) return null;
        int alpha = 255;
        if (m.group(4) != null) {
            alpha = Math.round(Float.parseFloat(m.group(4)) * 255);
        }
        if (alpha == 0) return null;
        int r = Math.min(255, Integer.parseInt(m.group(1)));
        int g = Math.min(255, Integer.parseInt(m.group(2)));
        int b = Math.min(255, Integer.parseInt(m.group(3)));
        return Color.rgb(r, g, b);
    }

    private void injectPageHooks(WebView view) {
        if (view == null) return;
        view.evaluateJavascript(THEME_SEND_JS, null);
    }

    /**
     * 监听默认网络变化。Wi-Fi 与蜂窝互切时系统会回调；Android 不会替 WebView 做
     * 「从直连 origin 换到公网 origin」的决策，这一层必须由 App 自己补上。
     */
    private void registerNetworkWatch() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                scheduleNetworkRecheck();
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
                scheduleNetworkRecheck();
            }

            @Override
            public void onLost(Network network) {
                scheduleNetworkRecheck();
            }
        };
        try {
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Throwable t) {
            networkCallback = null;
            AppLog.w("net", "注册网络变化监听失败：" + t);
        }
    }

    private void unregisterNetworkWatch() {
        if (networkCallback == null) return;
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            try {
                cm.unregisterNetworkCallback(networkCallback);
            } catch (Throwable ignored) {
                // Activity 销毁阶段尽力而为。
            }
        }
        networkCallback = null;
    }

    /** 回调可能连续来（available + capabilities + lost）；压到一次，避免重复发入口请求。 */
    private void scheduleNetworkRecheck() {
        uiHandler.removeCallbacks(networkRecheck);
        uiHandler.postDelayed(networkRecheck, 700);
    }

    private void onDefaultNetworkChanged() {
        if (webView == null || isFinishing() || isDestroyed()) return;
        if (!activityResumed) {
            networkChangedWhilePaused = true;
            return;
        }
        recheckNetworkNow();
    }

    /**
     * 按当前默认网络重做一次网络相关的动作：
     * - 公网页正失败：网络恢复后立刻取消退避重试，不等 15/30/60 秒；
     * - 直连页健康：网络刚换成蜂窝就立刻探一次，失败即回落，不等看门狗 12 秒；
     * - 公网页健康 / 离线：不打扰正在用的页面，等下一次变化或用户进入。
     */
    private void recheckNetworkNow() {
        if (webView == null || isFinishing() || isDestroyed()) return;
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        Network active = cm == null ? null : cm.getActiveNetwork();
        NetworkCapabilities caps = active == null || cm == null
                ? null : cm.getNetworkCapabilities(active);
        boolean online = caps != null
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        // VPN 下底层可能是 Wi-Fi，NetworkCapabilities 未必同时报 WIFI；把它算作局域网传输，
        // 不用「非 Wi-Fi 就立刻判死」的捷径，交给探活结果决定。
        boolean lanTransport = caps != null
                && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
        String signature = (online ? "online" : "offline") + "|" + (lanTransport ? "lan" : "other");
        if (!signature.equals(lastNetworkLog)) {
            lastNetworkLog = signature;
            AppLog.i("net", "网络变化 在线=" + online + " 局域网传输=" + lanTransport);
        }
        if (!online) return;
        if (pageFailed) {
            entryPolicy.onSuccess();
            uiHandler.removeCallbacks(entryRetryTick);
            publicUntil = 0;
            AppLog.i("net", "网络恢复，立即重试入口");
            enterDsh("network");
            return;
        }
        if (directOrigin != null) {
            uiHandler.removeCallbacks(lanWatchTick);
            lanWatchdog.reset();
            probeLanOnce(!lanTransport);
        }
    }

    private void scheduleKeyboardSuppression() {
        uiHandler.removeCallbacks(suppressKeyboard);
        uiHandler.postDelayed(suppressKeyboard, 180);
        uiHandler.postDelayed(suppressKeyboard, 800);
        uiHandler.postDelayed(suppressKeyboard, 1600);
    }

    private void doSuppressKeyboard() {
        if (webView == null || userTouchedPage) return;
        webView.clearFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(webView.getWindowToken(), 0);
        webView.evaluateJavascript(
                "(function(){try{var a=document.activeElement;"
                        + "if(a&&(a.tagName==='INPUT'||a.tagName==='TEXTAREA'||a.isContentEditable))a.blur();"
                        + "}catch(e){}})()", null);
        webView.evaluateJavascript(FOCUS_GUARD_JS, null);
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        Pairing latest = store.load();
        if (latest == null) {
            finish();
            return;
        }
        pairing = latest;
        boolean wantDirect = AppPrefs.lanDirectEnabled(this);
        if (wantDirect != lanDirectEnabledAtLoad) {
            lanDirectEnabledAtLoad = wantDirect;
            applyLanDirectSetting(wantDirect);
        }
        // 只有「从后台/别的页面回来」才算再次进入；首次 onCreate 后的那次 onResume 不算。
        boolean reentered = resumedPaused;
        resumedPaused = false;
        if (webView != null) {
            webView.onResume();
            webView.resumeTimers();
            webView.invalidate();
            injectPageHooks(webView);
            // 设置页可能刚改过「下拉重新加载」，回来立刻生效。
            if (pullRefresh != null) pullRefresh.setPullEnabled(AppPrefs.pullRefreshEnabled(this));
            // 从后台回来时直连地址可能已经不可达（离开家 / Wi-Fi 换了）：重新开始看守。
            if (directOrigin != null) startLanWatch();
            // 某些 SystemUI 在 activity resume 时会重置状态栏，重新按当前页面色上色。
            if (lastBarColor != Color.TRANSPARENT) applyBarColors(lastBarColor);
            if (reentered && (pageFailed || banner.getVisibility() == View.VISIBLE)) {
                // 上次出去时页面是错误/离线状态：再次进入要重做一次入口决策，
                // 而不是把坏页面原样提回前台（以前只能强杀 App）。
                reenterDsh();
            } else if (pageCommitted) {
                // 后台回来偶发空白 surface：探一次 DOM，空了就重载。
                checkBlankPage();
            }
        }
        if (networkChangedWhilePaused) {
            networkChangedWhilePaused = false;
            // 失败态已经由上面的 reenterDsh 重新决策；这里补的是「健康直连页在后台
            // 换到了蜂窝」：立刻探活，别等下一次 4 秒看门狗、更别等 12 秒。
            if (reentered && !pageFailed
                    && (banner == null || banner.getVisibility() != View.VISIBLE)) {
                recheckNetworkNow();
            }
        }
    }

    /**
     * 再次进入且上次停在失败态：先确认渲染进程还会说话，再重新做一次入口决策。
     *
     * 渲染进程被杀/卡死时 loadUrl、reload 都不会发出任何网络请求，也不会回调错误——
     * 页面永远停在坏状态，日志里「零请求」，以前唯一的出路是强杀 App。这里用一次求值探活：
     * 2.5 秒不回话就重建 Activity（等价于杀进程重开，但配对与设置都保留）。
     */
    private void reenterDsh() {
        if (webView == null) return;
        final long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastRendererRecoveryAt < RENDERER_RECOVERY_GAP_MS) {
            // 刚重建过：别在渲染进程还没暖起来时再探一遍，直接重新决策。
            enterDsh("reenter");
            return;
        }
        final int token = ++rendererProbeToken;
        try {
            webView.evaluateJavascript("1", value -> {
                if (token != rendererProbeToken) return;
                rendererProbeToken++; // 作废下面的超时分支
                enterDsh("reenter");
            });
        } catch (Throwable ignored) {
            // 抛异常本身就是「没回话」，交给超时分支处理。
        }
        uiHandler.postDelayed(() -> {
            if (token != rendererProbeToken) return;
            rendererProbeToken++;
            lastRendererRecoveryAt = android.os.SystemClock.elapsedRealtime();
            AppLog.w("web", "渲染进程 2.5s 没回话，重建 Activity");
            if (isDebugBuild()) {
                android.util.Log.d("Dsh2PhoneWeb", "renderer not responding, recreate activity");
            }
            recreate();
        }, RENDERER_PROBE_TIMEOUT_MS);
    }

    /** 设置页切换「局域网直连」后，按新值切到直连或公网（无需杀进程）。 */
    private void applyLanDirectSetting(boolean enabled) {
        if (webView == null || pairing == null) return;
        if (!enabled && directOrigin != null) {
            // 正在直连：立刻切回公网，避免继续复用已建立的直连会话。
            ++entryGeneration; // 作废在跑的直连决策
            stopLanWatch();
            usePublicEntry();
            hideBanner();
            pageCommitted = false;
            showLoading();
            loadEntry(entryUrl, "setting-off");
        } else if (enabled && directOrigin == null) {
            // 从公网切回自动：重新做一次直连决策，命中则直连，否则仍走公网。
            enterDsh("setting-on");
        }
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        stopLanWatch();
        // 记下「离开过前台」：onResume 靠它区分首次进入和再次进入。
        resumedPaused = true;
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyFallbackBars();
        if (webRoot != null) ViewCompat.requestApplyInsets(webRoot);
        if (webView != null) injectPageHooks(webView);
    }

    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setSafeBrowsingEnabled(true);
        String defaultUa = settings.getUserAgentString();
        settings.setUserAgentString(defaultUa + " " + AppIdentity.userAgent(this));

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false);

        // 只暴露两个无数据能力：状态栏取色、发送后收键盘。页面被限制在已配对 origin。
        webView.addJavascriptInterface(new NativeBridge(), "Dsh2PhoneNative");

        // WebView 默认可能没有把 native View 标记为 long-clickable，导致长按不进入
        // 文本选择 ActionMode；显式打开（不要设置 OnLongClickListener，否则会抢占）。
        webView.setLongClickable(true);
        webView.setHapticFeedbackEnabled(true);
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.setBackgroundColor(ContextCompat.getColor(this, R.color.app_background));
        if (isDebugBuild()) WebView.setWebContentsDebuggingEnabled(true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrl(request.getUrl());
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return interceptStatic(request);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                // 新的一次主框架导航：此前弹的横幅从此算「上一次导航留下的」，成功加载就收起。
                bannerLifetime.onNavigate();
                progress.setVisibility(View.VISIBLE);
                progress.setProgress(0);
                uiHandler.removeCallbacks(suppressKeyboard);
                if (entryUrl == null || entryUrl.equals(url)) userTouchedPage = false;
                applyFallbackBars();
                pageCommitted = false;
                // 新的一次导航：上一次的失败标记作废，等这次的错误回调再决定。
                pageFailed = false;
                pullRefresh.finishRefresh();
                showLoading();
                logPerf("pageStarted");
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                // 新页面已经画出来了：上一次导航留下的回落/离线提示到此为止，别继续挡内容。
                dismissStaleBanner();
                injectPageHooks(view);
                pageCommitted = true;
                pullRefresh.finishRefresh();
                hideLoading();
                onEntrySucceeded();
                AppLog.i("web", "页面已绘制 " + url);
                logPerf("commitVisible");
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progress.setVisibility(View.GONE);
                // 少数 WebView 不回调 onPageCommitVisible：加载完成后同样收掉旧横幅
                // （本次加载失败时 dismissStaleBanner 自己会跳过）。
                dismissStaleBanner();
                injectPageHooks(view);
                pageCommitted = true;
                pullRefresh.finishRefresh();
                hideLoading();
                onEntrySucceeded();
                scheduleKeyboardSuppression();
                logPerf("pageFinished");
                uiHandler.postDelayed(() -> logPerf("settled"), 3000);
                String title = view.getTitle();
                if (isDebugBuild()) {
                    android.util.Log.d("Dsh2PhoneWeb", "finished " + url + " title=" + title);
                    view.evaluateJavascript("(function(){return typeof window.Dsh2PhoneNative;})()",
                            value -> android.util.Log.d("Dsh2PhoneWeb", "bridge=" + value));
                }
                if (title == null) return;
                if (title.contains("未知设备") || title.contains("设备已被停用")
                        || title.contains("无效的访问方式")) {
                    pageFailed = true;
                    showBanner(R.string.web_auth_lost, R.string.web_repair, true, WebAppActivity.this::repair);
                } else if (title.contains("电脑端连接中")) {
                    // 隧道离线的中转页：HTTP 是 200，标题是唯一线索。这是「这台电脑端暂时
                    // 连不上」，按入口失败处理——直连的回落公网，公网的按退避自动重试。
                    onEntryFailed(R.string.web_offline);
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                            android.webkit.WebResourceResponse errorResponse) {
                if (!request.isForMainFrame()) return;
                pullRefresh.finishRefresh();
                int status = errorResponse.getStatusCode();
                if (isDebugBuild()) {
                    android.util.Log.d("Dsh2PhoneWeb", "http " + status + " " + request.getUrl());
                }
                AppLog.w("web", "主框架 HTTP " + status + " 直连=" + lastEntryDirect + " " + request.getUrl());
                if (status == 403) {
                    // 直连边缘的 403 可能只是局域网门禁还没同步设备列表（公网仍然可用），
                    // 先按入口失败回落一次；公网也 403 才是真的授权失效，才让用户重新配对。
                    if (lastEntryDirect) {
                        onEntryFailed(R.string.web_lan_fallback);
                        return;
                    }
                    pageCommitted = false;
                    pageFailed = true;
                    hideLoading();
                    showBanner(R.string.web_auth_lost, R.string.web_repair, true, WebAppActivity.this::repair);
                    return;
                }
                // 502 是直连边缘的「DSH 没应答」页，503 是公网 relay 的「电脑端连接中」页，
                // 404 是 relay 在隧道半死时给出的空路由。三种都按入口失败统一处理——以前
                // 这几个分支只弹横幅、不回落，页面就永久卡在死链路上，只能强杀 App。
                onEntryFailed(status == 503 || status == 502 ? R.string.web_offline : R.string.err_network);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (!request.isForMainFrame()) return;
                pullRefresh.finishRefresh();
                if (isDebugBuild()) {
                    android.util.Log.d("Dsh2PhoneWeb", "error " + request.getUrl()
                            + " code=" + error.getErrorCode() + " desc=" + error.getDescription());
                }
                AppLog.e("web", "主框架网络错误 code=" + error.getErrorCode()
                        + " desc=" + error.getDescription()
                        + " 直连=" + lastEntryDirect + " " + request.getUrl());
                // 直连会话中途断网（离开家 / Wi-Fi 切换）静默回落公网；公网也失败则退避重试。
                onEntryFailed(networkErrorMessage(error));
            }

            /** WebView 的网络错误比通用「网络失败」更有指向性：DNS 失败要让用户知道是解析问题。 */
            private int networkErrorMessage(WebResourceError error) {
                if (error == null) return R.string.err_network;
                switch (error.getErrorCode()) {
                    case WebViewClient.ERROR_HOST_LOOKUP:
                        return R.string.err_dns;
                    case WebViewClient.ERROR_CONNECT:
                        return R.string.err_connect;
                    case WebViewClient.ERROR_TIMEOUT:
                        return R.string.err_timeout;
                    default:
                        return R.string.err_network;
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // 渲染进程被杀后这个 WebView 实例就废了：重建 Activity 拿一个新的 WebView，
                // 而不是把用户丢回主页（那样下次进入还是同一个坏实例）。
                AppLog.e("web", "渲染进程退出 didCrash=" + (detail != null && detail.didCrash())
                        + " 地址=" + lastNavigatedUrl);
                Toast.makeText(WebAppActivity.this, R.string.generic_error, Toast.LENGTH_LONG).show();
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastRendererRecoveryAt < RENDERER_RECOVERY_GAP_MS) {
                    // 半分钟内又挂：多半是渲染进程反复崩，再重建就是闪屏循环，先退出。
                    finish();
                    return true;
                }
                lastRendererRecoveryAt = now;
                // 不在回调栈里直接重建：先让 WebViewClient 这轮回调退栈。
                uiHandler.post(WebAppActivity.this::recreate);
                return true;
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                // 直连边缘用自签证书：只认通过 relay 转介且锁定指纹的那张证书，
                // 指纹不匹配（LAN 内有人冒充 / 电脑端换了证书）立即取消并回落公网。
                if (directFp != null && isDirectUrl(error.getUrl())) {
                    android.net.http.SslCertificate certificate = error.getCertificate();
                    java.security.cert.X509Certificate x509 = certificate == null ? null : certificate.getX509Certificate();
                    if (x509 != null && LanDirect.certMatchesFp(x509, directFp)) {
                        handler.proceed();
                    } else {
                        handler.cancel();
                        AppLog.w("lan", "直连证书指纹不匹配（" + error.getUrl() + "），回落公网");
                        onEntryFailed(R.string.web_lan_fallback);
                    }
                    return;
                }
                if (pairing.allowBadCert) {
                    handler.proceed();
                    return;
                }
                if (sslDialogShown) {
                    handler.cancel();
                    return;
                }
                sslDialogShown = true;
                String host = Uri.parse(error.getUrl()).getHost();
                new MaterialAlertDialogBuilder(WebAppActivity.this)
                        .setTitle(R.string.web_ssl_title)
                        .setMessage(getString(R.string.web_ssl_message, host == null ? pairing.origin : host))
                        .setCancelable(false)
                        .setNegativeButton(R.string.web_ssl_cancel, (d, w) -> handler.cancel())
                        .setPositiveButton(R.string.web_ssl_continue, (d, w) -> {
                            pairing = pairing.withAllowBadCert(true);
                            store.setAllowBadCert(true);
                            handler.proceed();
                        })
                        .show();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage message) {
                if (isDebugBuild()) {
                    android.util.Log.d("Dsh2PhoneWeb", "console " + message.message()
                            + " @" + message.lineNumber());
                }
                return true;
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (newProgress >= 100) {
                    progress.setVisibility(View.GONE);
                } else {
                    progress.setVisibility(View.VISIBLE);
                    progress.setProgress(newProgress);
                }
            }

            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = filePathCallback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    fileChooser.launch(Intent.createChooser(intent, getString(R.string.app_name)));
                } catch (Exception e) {
                    fileCallback = null;
                    filePathCallback.onReceiveValue(null);
                    return false;
                }
                return true;
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture,
                                          android.os.Message resultMsg) {
                WebView.HitTestResult hit = view.getHitTestResult();
                if (hit != null && hit.getExtra() != null) {
                    Uri uri = Uri.parse(hit.getExtra());
                    if (sameOrigin(uri)) {
                        view.loadUrl(uri.toString());
                        return true;
                    }
                    showExternal(uri);
                    return true;
                }
                return false;
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                request.deny();
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin,
                                                           GeolocationPermissions.Callback callback) {
                callback.invoke(origin, false, false);
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) ->
                handleDownload(url, contentDisposition, mimeType));
    }

    /**
     * 静态资源的 App 侧缓存：命中直接本地返回；未命中时同步抓取并落盘。
     *
     * 只处理 GET + 同 origin 的 /assets/、/plugins/??、图标等；HTML、API、SSE、WS 不碰。
     * 任何异常都返回 null，交回 WebView 自己加载，保证不会因为缓存层白屏。
     */
    private WebResourceResponse interceptStatic(WebResourceRequest request) {
        if (staticCache == null || request == null) return null;
        Uri uri = request.getUrl();
        if (uri == null || !"GET".equalsIgnoreCase(request.getMethod())) return null;
        if (request.getRequestHeaders() != null
                && request.getRequestHeaders().containsKey("Range")) return null;
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return null;
        String path = uri.getPath();
        if (path == null || !isCacheablePath(path, uri.toString())) return null;
        if (!sameOrigin(uri)) return null;

        String url = uri.toString();
        String cacheKey = StaticCacheKey.of(url, directOrigin != null,
                pairing == null ? "/" : pairing.entryPath);
        if (cacheKey == null) return null;
        StaticCache.Entry hit = staticCache.get(cacheKey);
        if (hit == null) {
            // 1.3.12 及更早版本按完整 URL 写缓存；升级后的第一次加载沿用旧条目，
            // 不用在慢速公网上把整份前端再下一次。
            hit = staticCache.get(url);
        }
        if (hit != null) {
            try {
                InputStream in = new FileInputStream(hit.file);
                if (isDebugBuild()) {
                    android.util.Log.d("Dsh2PhoneCache", "HIT " + hit.size + "B " + path);
                }
                return buildStaticResponse(hit.mime, in, hit.size);
            } catch (IOException e) {
                return null;
            }
        }
        return fetchStatic(url, cacheKey, path);
    }

    private static boolean isCacheablePath(String path, String fullUrl) {
        // 注意：DSH 的插件 bundle 是 /plugins/??pkg@ver/client.js&rev=...
        // 第一个 ? 会被 Uri 当成 query 分隔符，getPath() 只剩 /plugins/，
        // 所以这里必须用完整 URL 判断 "??"。
        return fullUrl.contains("/assets/")
                || fullUrl.contains("/plugins/??")
                || path.endsWith("/favicon.svg")
                || path.endsWith("/manifest.webmanifest")
                || path.endsWith("/apple-touch-icon.png");
    }

    private WebResourceResponse fetchStatic(String url, String cacheKey, String path) {
        final Pairing current = pairing;
        final String direct = directFp;
        if (current == null) return null;
        boolean permit = false;
        HttpsURLConnection conn = null;
        boolean success = false;
        try {
            if (!cacheFetchPermits.tryAcquire(3, TimeUnit.SECONDS)) return null;
            permit = true;
            conn = (HttpsURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("User-Agent", AppIdentity.userAgent(this));
            String cookie = current.cookieHeader();
            if (!cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
            if (direct != null && isDirectUrl(url)) {
                LanDirect.pinFingerprint(conn, direct);
            } else if (current.allowBadCert) {
                Tls.allow(conn);
            }
            int status = conn.getResponseCode();
            if (status != 200) return null;
            String mime = normalizeMime(conn.getContentType());
            if (!isCacheableMime(mime)) return null;
            long length = conn.getContentLength();
            if (length > MAX_CACHE_ENTRY_BYTES) return null;

            InputStream in = conn.getInputStream();
            String encoding = conn.getContentEncoding();
            if (encoding != null) {
                String lower = encoding.toLowerCase(Locale.ROOT);
                if (lower.contains("gzip")) in = new GZIPInputStream(in);
                else if (lower.contains("deflate")) in = new InflaterInputStream(in);
            }
            byte[] body = StaticCache.readAll(in, MAX_CACHE_ENTRY_BYTES);
            if (body == null || body.length == 0) return null;
            // 个别 HttpURLConnection 实现会「透明解压但不报告 Content-Encoding」，
            // 用 gzip 魔数兜底，避免把压缩字节当明文喂给 WebView。
            if (encoding == null && body.length > 2
                    && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b) {
                body = StaticCache.readAll(
                        new GZIPInputStream(new ByteArrayInputStream(body)), MAX_CACHE_ENTRY_BYTES);
                if (body == null || body.length == 0) return null;
            }
            staticCache.put(cacheKey, mime, body);
            success = true;
            if (isDebugBuild()) {
                android.util.Log.d("Dsh2PhoneCache", "MISS " + body.length + "B " + path);
            }
            return buildStaticResponse(mime, new ByteArrayInputStream(body), body.length);
        } catch (Throwable t) {
            if (isDebugBuild()) {
                android.util.Log.d("Dsh2PhoneCache", "FAIL " + path + " " + t);
            }
            return null;
        } finally {
            // 成功时保留连接给 HttpURLConnection 池复用，减少首次加载的 TLS 握手。
            if (conn != null && !success) conn.disconnect();
            if (permit) cacheFetchPermits.release();
        }
    }

    private WebResourceResponse buildStaticResponse(String mime, InputStream in, long length) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", mime);
        headers.put("Content-Length", String.valueOf(length));
        headers.put("Cache-Control", "public, max-age=31536000, immutable");
        String encoding = needsUtf8(mime) ? "UTF-8" : null;
        return new WebResourceResponse(mime, encoding, 200, "OK", headers, in);
    }

    private static String normalizeMime(String raw) {
        if (raw == null) return "application/octet-stream";
        int semi = raw.indexOf(';');
        return (semi >= 0 ? raw.substring(0, semi) : raw).trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isCacheableMime(String mime) {
        if (mime == null || mime.isEmpty()) return false;
        return mime.startsWith("text/")
                || mime.contains("javascript")
                || mime.contains("json")
                || mime.startsWith("image/")
                || mime.startsWith("font/")
                || mime.contains("woff")
                || mime.contains("truetype")
                || mime.contains("opentype");
    }

    private static boolean needsUtf8(String mime) {
        return mime.startsWith("text/")
                || mime.contains("javascript")
                || mime.contains("json")
                || mime.contains("svg");
    }

    private void injectCookies() {
        CookieManager manager = CookieManager.getInstance();
        manager.setAcceptCookie(true);
        for (Cookie cookie : pairing.cookies) {
            if (cookie.isExpired()) continue;
            manager.setCookie(activeOrigin + "/", cookie.toHeaderValue());
        }
        manager.flush();
    }

    private boolean handleUrl(Uri uri) {
        if (uri == null) return true;
        String scheme = uri.getScheme();
        if ("http".equals(scheme) || "https".equals(scheme)) {
            if (sameOrigin(uri)) return false;
            showExternal(uri);
            return true;
        }
        if ("mailto".equals(scheme) || "tel".equals(scheme)) {
            showExternal(uri);
            return true;
        }
        return true;
    }

    private boolean sameOrigin(Uri uri) {
        Uri origin = Uri.parse(activeOrigin);
        if (uri.getScheme() == null || !uri.getScheme().equalsIgnoreCase(origin.getScheme())) return false;
        if (uri.getHost() == null || !uri.getHost().equalsIgnoreCase(origin.getHost())) return false;
        return effectivePort(uri) == effectivePort(origin);
    }

    private int effectivePort(Uri uri) {
        if (uri.getPort() > 0) return uri.getPort();
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        return "https".equals(scheme) ? 443 : ("http".equals(scheme) ? 80 : -1);
    }

    private void showExternal(Uri uri) {
        if (externalDialogShown) return;
        externalDialogShown = true;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.web_external_title)
                .setMessage(getString(R.string.web_external_message, uri.toString()))
                .setCancelable(true)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.web_external_open, (d, w) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception e) {
                        Toast.makeText(this, R.string.generic_error, Toast.LENGTH_SHORT).show();
                    }
                })
                .setOnDismissListener(d -> externalDialogShown = false)
                .show();
    }

    private void handleDownload(String url, String contentDisposition, String mimeType) {
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
            Toast.makeText(this, R.string.web_download_unsupported, Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Uri source = Uri.parse(url);
            // DownloadManager 无法锁定自签证书：直连同源下载一律改写到公网等价地址。
            boolean direct = isDirectUrl(url);
            String requestUrl = direct ? toPublicUrl(source) : url;
            Uri target = Uri.parse(requestUrl);
            String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
            DownloadManager.Request request = new DownloadManager.Request(target);
            request.setTitle(fileName);
            request.setDescription(pairing.origin);
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, fileName);
            String cookies = pairing.cookieHeader();
            boolean sameOriginTarget = direct ? sameOrigin(source) : sameOrigin(target);
            if (!cookies.isEmpty() && sameOriginTarget) {
                request.addRequestHeader("Cookie", cookies);
            }
            request.addRequestHeader("User-Agent", AppIdentity.userAgent(this));
            if (mimeType != null && !mimeType.isEmpty()) request.setMimeType(mimeType);
            DownloadManager manager = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager != null) {
                manager.enqueue(request);
                Toast.makeText(this, R.string.web_download_started, Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, R.string.web_download_unsupported, Toast.LENGTH_LONG).show();
        }
    }

    private void showBanner(int messageRes, int actionRes, boolean error, Runnable action) {
        banner.setVisibility(View.VISIBLE);
        bannerLifetime.show();
        bannerText.setText(messageRes);
        bannerAction.setText(actionRes);
        int bg = error ? R.color.error_banner_background : R.color.warning_banner_background;
        int fg = error ? R.color.error_banner_text : R.color.warning_banner_text;
        banner.setCardBackgroundColor(ContextCompat.getColor(this, bg));
        bannerText.setTextColor(ContextCompat.getColor(this, fg));
        bannerAction.setTextColor(ContextCompat.getColor(this, fg));
        bannerAction.setOnClickListener(v -> {
            hideBanner();
            action.run();
        });
    }

    private void hideBanner() {
        banner.setVisibility(View.GONE);
        bannerLifetime.hide();
    }

    /**
     * 收掉「上一次导航」留下的横幅：局域网回落通知、离线中转提示等。
     *
     * 本次加载失败时保留（{@link BannerLifetime#shouldDismiss(boolean)} 会跳过）：
     * 错误横幅是用户唯一的重试入口，等下一次导航成功再清。
     */
    private void dismissStaleBanner() {
        if (bannerLifetime.shouldDismiss(pageFailed)) hideBanner();
    }

    private void repair() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra(MainActivity.EXTRA_SCAN_NOW, true);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }

    /**
     * 返回键：先让页面自己处理（关掉最上层浮层）→ 再看网页历史 → 最后回 App 主页。
     *
     * DSH 的 Web GUI 不写 URL 历史，所以「后退」实际是「关浮层」；浮层关掉后再按
     * 一次就回主页（主页用 REORDER_TO_FRONT 提到前台，WebView 实例与页面状态都保留）。
     */
    private void handleBack() {
        if (webView == null) {
            finish();
            return;
        }
        // App 自己的错误横幅也是盖在页面上的浮层，先收掉它。
        if (banner != null && banner.getVisibility() == View.VISIBLE) {
            hideBanner();
            return;
        }
        if (backPending) return;
        backPending = true;
        // 页面卡死 / JS 不回调时也要能退出，不让返回键失灵。
        uiHandler.postDelayed(backTimeout, 400);
        webView.evaluateJavascript(BACK_DISMISS_JS, value -> {
            uiHandler.removeCallbacks(backTimeout);
            if (!backPending) return; // 已由超时兜底处理
            backPending = false;
            if ("true".equals(value)) return; // 页面已接管（关掉了浮层）
            backFallback();
        });
    }

    private void backFallback() {
        if (webView == null) {
            finish();
            return;
        }
        if (webView.canGoBack()) {
            // 少数页面（如 PDF 预览）会走真实同文档历史，这时按浏览器语义后退。
            webView.goBack();
            return;
        }
        // 回主页但不 finish：保留 WebView/页面状态，下次进入直接复用。
        // 但「把主页提到前台」会被系统当成又一次 open 过渡（新旧两层都朝左），
        // 与进入方向相同，看着像卡了一下再滑一遍。这里显式换成 close 的动效：
        // 网页向右滑出、主页从左侧回位，方向与进入相反。
        Intent home = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        ActivityOptions closeTransition = ActivityOptions.makeCustomAnimation(
                this, R.anim.slide_in_left, R.anim.slide_out_right);
        startActivity(home, closeTransition.toBundle());
    }

    private boolean isDebugBuild() {
        return (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    @Override
    protected void onDestroy() {
        activityResumed = false;
        unregisterNetworkWatch();
        uiHandler.removeCallbacks(networkRecheck);
        stopLanWatch();
        uiHandler.removeCallbacks(suppressKeyboard);
        uiHandler.removeCallbacks(backTimeout);
        uiHandler.removeCallbacks(loadingTimeout);
        uiHandler.removeCallbacks(entryRetryTick);
        rendererProbeToken++;
        entryPolicy.onSuccess();
        blankCheckToken++;
        backPending = false;
        lanExecutor.shutdownNow();
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        if (webView != null) {
            webView.stopLoading();
            webView.removeJavascriptInterface("Dsh2PhoneNative");
            webView.setWebChromeClient(null);
            webView.setWebViewClient(null);
            if (webView.getParent() instanceof android.view.ViewGroup) {
                ((android.view.ViewGroup) webView.getParent()).removeView(webView);
            }
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
