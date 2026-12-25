package com.ahmed.routerai;

import android.content.Context;
import android.content.Intent;
import android.app.AppOpsManager;
import android.app.usage.NetworkStats;
import android.app.usage.NetworkStatsManager;
import android.os.Process;
import android.provider.Settings;
import java.io.File;
import java.io.FileOutputStream;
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
    /** One owner at a time for anything that binds the process to the Wi-Fi
     *  network: a diagnostic capture must not collide with a connect. */
    static boolean acquireConnectGuard(){ return CONNECT_GUARD.compareAndSet(false,true); }
    static void releaseConnectGuard(){ CONNECT_GUARD.set(false); }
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
    /** Same allowlist the core enforces, so the UI never fills/refuses late. */
    @JavascriptInterface public boolean isAllowedGateway(String host){ return RouterCore.isAllowedGateway(host); }
    /** Export writes to Downloads via MediaStore, which needs API 29+.
     * The UI asks first instead of offering a button that always fails. */
    @JavascriptInterface public boolean canExport(){ return Build.VERSION.SDK_INT>=Build.VERSION_CODES.Q; }
    @JavascriptInterface public String lastExportError(){ return lastExportError; }
    @JavascriptInterface public String appVersion(){
        try{return context.getPackageManager().getPackageInfo(context.getPackageName(),0).versionName;}
        catch(Exception e){return "unknown";}
    }
    @JavascriptInterface public long buildCode(){
        try{return context.getPackageManager().getPackageInfo(context.getPackageName(),0).getLongVersionCode();}
        catch(Exception e){return -1;}
    }
    @JavascriptInterface public int androidSdk(){ return Build.VERSION.SDK_INT; }
    @JavascriptInterface public String deviceModel(){ return Build.MANUFACTURER+" "+Build.MODEL; }
    /** Share-sheet export only: JS redacts values before stringify;
     * native never modifies the payload. JsonCheck + assertNoSecrets
     * only refuse. No upload, no network, no embedded key. */
    @JavascriptInterface public boolean shareDiagnosticReport(String payload){
        lastExportError="";
        try{
            if(payload==null||payload.length()>1048576){lastExportError="payload-empty-or-too-large";return false;}
            if(!JsonCheck.isValid(payload)){lastExportError="export-json-invalid";return false;}
            if(!assertNoSecrets(payload)){lastExportError="secret-pattern-detected-export-refused";return false;}
            File dir=new File(context.getCacheDir(),"diagnostics");
            if(!dir.exists()&&!dir.mkdirs()){lastExportError="cache-dir-failed";return false;}
            File f=new File(dir,"router-diagnostic.json");
            try(FileOutputStream os=new FileOutputStream(f)){os.write(payload.getBytes(StandardCharsets.UTF_8));}
            Uri uri=Uri.parse("content://"+context.getPackageName()+".fileprovider/diagnostics/router-diagnostic.json");
            Intent send=new Intent(Intent.ACTION_SEND);
            send.setType("application/json");
            send.putExtra(Intent.EXTRA_STREAM,uri);
            send.putExtra(Intent.EXTRA_SUBJECT,"تقرير تشخيصي — راوتر الذكي");
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser=Intent.createChooser(send,"ابعت التقرير التشخيصي");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(chooser);
            return true;
        }catch(Exception e){lastExportError=e.getClass().getSimpleName();return false;}
    }
    @JavascriptInterface public boolean saveExport(String payload){
        lastExportError="";
        try{
            if(payload==null||payload.length()>1048576){lastExportError="payload-empty-or-too-large";return false;}
            if(!JsonCheck.isValid(payload)){lastExportError="export-json-invalid";return false;}
            if(!assertNoSecrets(payload)){lastExportError="secret-pattern-detected-export-refused";return false;}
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
        if(!acquireConnectGuard()){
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
                deliver(r.verdict,r.steps,r.detail,r.verdictMarkersJson,r.postLoginJson,r.attemptId,r.fieldsJson,r.sentFieldsJson);
            } finally { try{cm.bindProcessToNetwork(null);}catch(Exception ignored){} }
          } finally { releaseConnectGuard(); }
        }}).start();
    }
    @JavascriptInterface public void captureDiagnostic(final String ip){
        if(!acquireConnectGuard()){
            java.util.List<String> st=new java.util.ArrayList<>(); st.add("في محاولة ربط شغالة بالفعل.");
            deliver("busy",st,"استنى نتيجتها؛ مش هنبدأ التقاط في نفس الوقت.");
            return;
        }
        new Thread(new Runnable(){@Override public void run(){
            String json;
            try{ json=RouterCore.capture(ip,new RouterCore.Listener(){
                @Override public void stage(String s,String m){deliverStage(s,m);} }); }
            catch(Exception e){ json="{\"capture\":\"error\"}"; }
            finally { releaseConnectGuard(); }
            final String js="window.__routerCapture && window.__routerCapture("+JSONObject.quote(json)+");";
            webView.post(new Runnable(){@Override public void run(){webView.evaluateJavascript(js,null);}});
        }}).start();
    }
    @JavascriptInterface public boolean hasUsageAccess(){
        try{
            AppOpsManager ops=(AppOpsManager)context.getSystemService(Context.APP_OPS_SERVICE);
            int mode=ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,Process.myUid(),context.getPackageName());
            return mode==AppOpsManager.MODE_ALLOWED;
        }catch(Exception e){return false;}
    }
    @JavascriptInterface public void openUsageAccessSettings(){
        try{ Intent i=new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); context.startActivity(i); }catch(Exception ignored){}
    }
    /** Wi-Fi bytes measured on THIS phone only (NetworkStatsManager).
     * Not the WE account total and not router counters. -1 = no access. */
    @JavascriptInterface public long wifiBytesMeasuredOnDevice(long days){
        if(!hasUsageAccess())return -1;
        try{
            NetworkStatsManager nsm=(NetworkStatsManager)context.getSystemService(Context.NETWORK_STATS_SERVICE);
            long end=System.currentTimeMillis(), start=end-Math.max(1,days)*86400000L;
            NetworkStats.Bucket b=nsm.querySummaryForDevice(android.net.ConnectivityManager.TYPE_WIFI,null,start,end);
            return b==null?-1:b.getRxBytes()+b.getTxBytes();
        }catch(Exception e){return -1;}
    }
    @JavascriptInterface public boolean openMyWe(){
        try{ Intent i=new Intent(Intent.ACTION_VIEW,Uri.parse("https://my.te.eg/"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); context.startActivity(i); return true; }
        catch(Exception e){return false;}
    }
    // Defense in depth: JS already sanitizes, but native export never
    // writes known secret patterns verbatim to Downloads.
    static boolean assertNoSecrets(String payload){
        if(payload==null)return false;
        return !payload.matches("(?s).*(?i)(sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{10,}|ghp_[A-Za-z0-9]{10,}|xox[baprs]-[A-Za-z0-9-]{10,}|Bearer\\s+[A-Za-z0-9._~+/=-]{8,}|\\b[0-9a-f]{64}\\b|https?://[^\\s\"?]+\\?[^\\s\"]+|(?:password|passwd|pwd|token|secret|cookie|session(?:id)?|frm_password|fakepaspassword|psk|presharedkey|keypassphrase|wlan_pass|passphrase|wpapsk)\"?\\s*[:=]\\s*\"?(?!<redacted>)(?!(?:password|text|hidden|radio|checkbox|submit|button)(?:[,.,،\\s\"']|$))[^\\s،,\"'<>}]+).*");
    }
    private void deliverStage(String stage,String message){
        final String js="window.__routerStage && window.__routerStage("+JSONObject.quote(stage==null?"":stage)+","+JSONObject.quote(message==null?"":message)+");";
        webView.post(new Runnable(){@Override public void run(){webView.evaluateJavascript(js,null);}});
    }
    private void deliver(String verdict,List<String> steps,String detail){deliver(verdict,steps,detail,"[]","{}","","[]","[]");}
    private void deliver(String verdict,List<String> steps,String detail,String verdictMarkersJson,String postLoginJson,String attemptId,String fieldsJson,String sentFieldsJson){
        StringBuilder sb=new StringBuilder("{\"verdict\":"+JSONObject.quote(verdict==null?"":verdict)+",\"steps\":[");
        for(int i=0;i<steps.size();i++){if(i>0)sb.append(',');sb.append(JSONObject.quote(steps.get(i)==null?"":steps.get(i)));}
        sb.append("],\"detail\":").append(JSONObject.quote(detail==null?"":detail)).append(",\"attemptId\":").append(JSONObject.quote(attemptId==null?"":attemptId)).append(",\"fields\":").append(fieldsJson==null?"[]":fieldsJson).append(",\"sentFields\":").append(sentFieldsJson==null?"[]":sentFieldsJson).append(",\"verdictMarkers\":").append(verdictMarkersJson==null?"[]":verdictMarkersJson).append(",\"postLogin\":").append(postLoginJson==null?"{}":postLoginJson).append(",\"routerActivity\":["); java.util.List<String> acts=RouterCore.routerActivityJson(); for(int i=0;i<acts.size();i++){if(i>0)sb.append(",");sb.append(acts.get(i));} sb.append("]}");
        final String js="window.__routerResult && window.__routerResult("+sb+");";
        webView.post(new Runnable(){@Override public void run(){webView.evaluateJavascript(js,null);}});
    }
}
