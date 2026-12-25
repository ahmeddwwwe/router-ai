package com.ahmed.routerai;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import java.util.List;

/** Thin Android wrapper around RouterCore (the tested production logic). */
public class RouterBridge {
    private final Context context; private final WebView webView;
    public RouterBridge(Context context, WebView webView) {
        this.context = context.getApplicationContext(); this.webView = webView;
    }
    @JavascriptInterface public String gateway() {
        try {
            WifiManager wm=(WifiManager)context.getSystemService(Context.WIFI_SERVICE);
            if(wm==null)return ""; DhcpInfo d=wm.getDhcpInfo();
            if(d==null||d.gateway==0)return ""; int g=d.gateway;
            return (g&0xff)+"."+((g>>8)&0xff)+"."+((g>>16)&0xff)+"."+((g>>24)&0xff);
        } catch(Exception e){ return ""; }
    }
    @JavascriptInterface public long cooldownMs(){ return RouterCore.cooldownRemainingMs(); }
    @JavascriptInterface public void connect(final String ip, final String user, final String pass) {
        new Thread(new Runnable(){ @Override public void run(){
            RouterCore.Result r=RouterCore.connect(ip,user,pass,new RouterCore.Listener(){
                @Override public void stage(String stage,String message){ deliverStage(stage,message); }
            });
            deliver(r.verdict,r.steps,r.detail);
        }}).start();
    }
    private static String esc(String s){return s==null?"":s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r"," ").replace("<","\\u003c").replace(">","\\u003e");}
    private void deliverStage(String stage,String message){
        final String js="window.__routerStage && window.__routerStage(\""+esc(stage)+"\",\""+esc(message)+"\");";
        webView.post(new Runnable(){@Override public void run(){webView.evaluateJavascript(js,null);}});
    }
    private void deliver(String verdict,List<String> steps,String detail){
        StringBuilder sb=new StringBuilder("{\"verdict\":\""+esc(verdict)+"\",\"steps\":[");
        for(int i=0;i<steps.size();i++){if(i>0)sb.append(',');sb.append('"').append(esc(steps.get(i))).append('"');}
        sb.append("],\"detail\":\"").append(esc(detail)).append("\"}");
        final String js="window.__routerResult && window.__routerResult("+sb+");";
        webView.post(new Runnable(){@Override public void run(){webView.evaluateJavascript(js,null);}});
    }
}
