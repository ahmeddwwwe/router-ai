package com.ahmed.routerai;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.net.http.SslError;
import android.webkit.DownloadListener;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * راوتري الذكي — Demo build.
 * The whole UI lives in local assets (HTML/CSS/JS) and Demo mode is fully
 * offline. Navigation/resource loads outside file:///android_asset/ are
 * blocked here. The only network path is RouterBridge: an optional,
 * user-initiated connection attempt to an RFC1918 LAN router address.
 *
 * WebView hardening notes:
 * - setAllowFileAccess(false) does NOT block file:///android_asset/ or
 *   file:///android_res/: per Android docs it disables general file-system
 *   access only, while bundled assets/resources remain reachable. So the
 *   bundled UI still loads, but arbitrary file:// paths do not.
 * - RouterNative bridge is exposed only to this exact bundled UI; remote
 *   navigation/subresources are blocked, so no remote page can reach it.
 */
public class MainActivity extends Activity {
    private static final String ASSET_PREFIX = "file:///android_asset/";
    /** Exact bundled files the demo UI is allowed to load. Anything else,
     *  including other asset paths or traversal attempts, is rejected. */
    private static final Set<String> ALLOWED_ASSETS = new HashSet<>(Arrays.asList(
            ASSET_PREFIX + "index.html",
            ASSET_PREFIX + "app.css",
            ASSET_PREFIX + "app.js"));
    private WebView webView;

    private static boolean isAllowedAssetUrl(String url) {
        if (url == null) return false;
        int fragment = url.indexOf('#');
        String withoutFragment = fragment >= 0 ? url.substring(0, fragment) : url;
        return ALLOWED_ASSETS.contains(withoutFragment);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WebView.setWebContentsDebuggingEnabled(false);
        webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // localStorage for demo state
        s.setAllowFileAccess(false);           // assets still load (see class doc)
        s.setAllowContentAccess(false);
        // Deprecated since API 30 and already false by default there, but set
        // explicitly so behaviour is pinned on every supported API level.
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setSaveFormData(false);
        s.setBlockNetworkLoads(true);          // demo is offline; assets unaffected
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setGeolocationEnabled(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            s.setSafeBrowsingEnabled(true);
        }
        // Downloads are not part of the offline demo surface.
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent,
                                        String contentDisposition, String mimeType,
                                        long contentLength) {
                // Intentionally ignored in the offline demo.
            }
        });
        // Bridge is exposed only to the bundled local UI: navigation and
        // subresources outside the exact asset allowlist are blocked below,
        // so no remote page can ever reach RouterNative.
        webView.addJavascriptInterface(new RouterBridge(this, webView), "RouterNative");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // Demo build: only the exact bundled UI files may load; block
                // all else (http/https/intent/other file paths) without
                // opening any external app.
                return !isAllowedAssetUrl(request.getUrl().toString());
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                              WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (isAllowedAssetUrl(url)) {
                    return null; // let WebView serve the exact bundled asset
                }
                // Reject every non-asset subresource (network, content://,
                // arbitrary file://) with an empty 403 response.
                return new WebResourceResponse(
                        "text/plain", "UTF-8", 403, "Forbidden",
                        Collections.<String, String>emptyMap(),
                        new ByteArrayInputStream(new byte[0]));
            }
        });
        setContentView(webView);
        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(ASSET_PREFIX + "index.html");
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override protected void onPause() {
        super.onPause();
        if (webView != null) webView.evaluateJavascript(
            "var p=document.querySelector('#routerPass');if(p){p.value='';p.type='password';}", null);
    }
    @Override
    public void onBackPressed() {
        // SPA back: the UI closes an open dialog first, then returns to the
        // home screen; only when it reports "not handled" do we leave.
        // (WebView history alone would exit the app from any screen/dialog.)
        webView.evaluateJavascript(
            "window.__routerBack ? window.__routerBack() : false",
            new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String handled) {
                    if (!"true".equals(handled)) MainActivity.super.onBackPressed();
                }
            });
    }
}
