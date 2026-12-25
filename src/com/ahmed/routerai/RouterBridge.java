package com.ahmed.routerai;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.LinkProperties;
import android.net.RouteInfo;
import java.net.InetAddress;
import android.os.Build;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import java.util.List;
import org.json.JSONObject;

/** Thin Android wrapper around RouterCore (the tested production logic). */
public class RouterBridge {
    private static final java.util.concurrent.atomic.AtomicBoolean CONNECT_GUARD=new java.util.concurrent.atomic.AtomicBoolean(false);
    private final Context context; private final WebView webView;
    private volatile String lastExportError="";
    public RouterBridge(Context context, WebView webView) {
        this.context = context.getApplicationContext(); this.webView = webView;
        final android.content.SharedPreferences prefs=this.context.getSharedPreferences("router-cert-pins",Context.MODE_PRIVATE);
        RouterCore.setCertPinStore(new RouterCore.CertPinStore(){
            public String get(String host){return prefs.getString(host,null);}
            public void put(String host,String pin){prefs.edit().putString(host,pin).apply();}
        });
    }
    @JavascriptInterface public String gateway() {
        try {
            ConnectivityManager cm=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if(cm!=null) for(Network n:cm.getAllNetworks()){
                NetworkCapabilities cap=cm.getNetworkCapabilities(n);
                if(cap!=null&&cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)){
                    String g=gatewayFor(cm,n); if(!g.isEmpty())return g; break;
                }
            }
        } catch(Exception ignored){}
        try {
            WifiManager wm=(WifiManager)context.getSystemService(Context.WIFI_SERVICE);
            if(wm==null)return ""; DhcpInfo d=wm.getDhcpInfo();
            if(d==null||d.gateway==0)return ""; int g=d.gateway;
            return (g&0xff)+"."+((g>>8)&0xff)+"."+((g>>16)&0xff)+"."+((g>>24)&0xff);
        } catch(Exception e){ return ""; }
    }
    static String gatewayFor(ConnectivityManager cm,Network wifi){
        try{
            LinkProperties lp=cm.getLinkProperties(wifi); if(lp==null)return "";
            for(RouteInfo route:lp.getRoutes()){
                if(route.isDefaultRoute()){
                    InetAddress gw=route.getGateway();
                    if(gw!=null&&!gw.isAnyLocalAddress())return gw.getHostAddress();
                }
            }
        }catch(Exception ignored){}
        return "";
    }
    @JavascriptInterface public long cooldownMs(){ return RouterCore.cooldownRemainingMs(); }
    @JavascriptInterface public String lastExportError(){ return lastExportError; }
    @JavascriptInterface public boolean saveExport(String payload){
        lastExportError="";
        try{
            payload=redactExport(payload);
            if(!assertNoSecrets(payload)){lastExportError="secret-pattern-detected-export-refused";return false;}
            if(payload==null||payload.length()>1048576){lastExportError="payload-empty-or-too-large";return false;}
            if(Build.VERSION.SDK_INT>=29){
                ContentValues v=new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME,"router-ai-backup.json");
                v.put(MediaStore.Downloads.MIME_TYPE,"application/json");
                v.put(MediaStore.Downloads.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS);
                Uri uri=context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,v);
                if(uri==null){lastExportError="mediastore-insert-failed";return false;}
                try(OutputStream os=context.getContentResolver().openOutputStream(uri)){ if(os==null){lastExportError="mediastore-open-failed";return false;} os.write(payload.getBytes(StandardCharsets.UTF_8)); }
                return true;
            }
            lastExportError="android-version-unsupported"; return false; // no false success on old Android without storage permission flow
        }catch(Exception e){lastExportError=e.getClass().getSimpleName();return false;}
    }
    @JavascriptInterface public void connect(final String ip, final String user, final String pass) {
        if(!CONNECT_GUARD.compareAndSet(false,true)){
            java.util.List<String> st=new java.util.ArrayList<>(); st.add("في محاولة ربط شغالة بالفعل.");
            deliver("busy",st,"استنى نتيجتها؛ مش هنبدأ محاولة تانية ولا هنفك ربط الشبكة من تحت المحاولة الشغالة.");
            return;
        }
        new Thread(new Runnable(){ @Override public void run(){
          try{
            ConnectivityManager cm=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network wifi=null;
            try{
                if(cm!=null) for(Network n:cm.getAllNetworks()){
                    NetworkCapabilities cap=cm.getNetworkCapabilities(n);
                    if(cap!=null&&cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)){wifi=n;break;}
                }
            }catch(Exception ignored){}
            String gw=gatewayFor(cm,wifi); if(gw.isEmpty())gw=gateway();
            if(wifi==null){
                java.util.List<String> st=new java.util.ArrayList<>(); st.add("الهاتف مش متصل بواي فاي دلوقتي.");
                deliver("rejected",st,"فعّل الواي فاي واتصل بشبكة البيت الأول، وبعدين حاول تاني. ما بعتنا أي بيانات.");
                return;
            }
            if(gw.isEmpty()||!gw.equals(ip==null?"":ip.trim())){
                java.util.List<String> st=new java.util.ArrayList<>(); st.add("بوابة الواي فاي الحالية مش هي العنوان المطلوب.");
                deliver("rejected",st,"استخدم عنوان البوابة المكتشف من الشبكة الحالية، وتأكد إنك على واي فاي البيت مش شبكة تانية. ما بعتنا أي بيانات.");
                return;
            }
            boolean bound=false;
            try{ bound=cm!=null&&cm.bindProcessToNetwork(wifi); }catch(Exception ignored){}
            if(!bound){
                java.util.List<String> st=new java.util.ArrayList<>(); st.add("ما قدرناش نربط الاتصال بشبكة الواي فاي.");
                deliver("rejected",st,"ما بعتنا أي بيانات عشان ما تخرجش عبر بيانات الهاتف أو VPN.");
                return;
            }
            try{
                RouterCore.Result r=RouterCore.connect(ip,user,pass,new RouterCore.Listener(){
                    @Override public void stage(String stage,String message){ deliverStage(stage,message); }
                });
                deliver(r.verdict,r.steps,r.detail);
            } finally { try{cm.bindProcessToNetwork(null);}catch(Exception ignored){} }
          } finally { CONNECT_GUARD.set(false); }
        }}).start();
    }
    // Full JSON string escaping: quotes, backslash, all control chars,
    // and JS line separators. The previous version missed \t and other
    // control characters, which could break/invalid the delivered JSON.
    private static String esc(String s){
        if(s==null)return "";
        StringBuilder out=new StringBuilder(s.length()+16);
        for(int i=0;i<s.length();i++){char c=s.charAt(i);
            switch(c){
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '<': out.append("\\u003c"); break;
                case '>': out.append("\\u003e"); break;
                case '&': out.append("\\u0026"); break;
                case '\u2028': out.append("\\u2028"); break;
                case '\u2029': out.append("\\u2029"); break;
                default:
                    if(c<0x20) out.append(String.format("\\u%04x",(int)c));
                    else out.append(c);
            }
        }
        return out.toString();
    }
    // Defense in depth: JS already sanitizes, but native export never
    // writes known secret patterns verbatim to Downloads.
    static boolean assertNoSecrets(String payload){
        if(payload==null)return false;
        return !payload.matches("(?s).*(?i)(sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{10,}|ghp_[A-Za-z0-9]{10,}|xox[baprs]-[A-Za-z0-9-]{10,}|Bearer\\s+[A-Za-z0-9._~+/=-]{8,}).*");
    }
    static String redactExport(String payload){
        if(payload==null)return null;
        String out=payload;
        out=out.replaceAll("(?i)(sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{10,}|ghp_[A-Za-z0-9]{10,}|xox[baprs]-[A-Za-z0-9-]{10,})","<redacted>");
        out=out.replaceAll("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]{8,}","$1<redacted>");
        out=out.replaceAll("(?i)(\"(?:password|passwd|pwd|api[-_ ]?key|access[-_ ]?token|token|secret|cookie|session|frm_password|fakepaspassword)\"\\s*:\\s*\")[^\"]*(\")","$1<redacted>$2");
        out=out.replaceAll("(?i)((?:password|passwd|pwd|api[-_ ]?key|access[-_ ]?token|token|secret|cookie|session|frm_password|fakepaspassword|باسورد|كلمة المرور)\\s*[:=]\\s*)\\S+","$1<redacted>");
        return out;
    }
    private void deliverStage(String stage,String message){
        final String js="window.__routerStage && window.__routerStage("+JSONObject.quote(stage==null?"":stage)+","+JSONObject.quote(message==null?"":message)+");";
        webView.post(new Runnable(){@Override public void run(){webView.evaluateJavascript(js,null);}});
    }
    private void deliver(String verdict,List<String> steps,String detail){
        StringBuilder sb=new StringBuilder("{\"verdict\":"+JSONObject.quote(verdict==null?"":verdict)+",\"steps\":[");
        for(int i=0;i<steps.size();i++){if(i>0)sb.append(',');sb.append(JSONObject.quote(steps.get(i)==null?"":steps.get(i)));}
        sb.append("],\"detail\":").append(JSONObject.quote(detail==null?"":detail)).append("}");
        final String js="window.__routerResult && window.__routerResult("+sb+");";
        webView.post(new Runnable(){@Override public void run(){webView.evaluateJavascript(js,null);}});
    }
}
