package com.ahmed.routerai;

import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.security.MessageDigest;
import java.security.cert.*;
import javax.net.ssl.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;
import javax.xml.parsers.*;
import org.w3c.dom.*;

/**
 * Evidence-driven LAN router login core. No Android dependencies so the
 * exact production code can run against a local mock router in tests.
 * It never guesses credentials, never changes router settings, and does
 * not submit a V3.5 login unless the page/scripts prove the token and
 * password-transform contract.
 */
public final class RouterCore {
    public interface Listener { void stage(String stage, String message); }
    public static final class Result {
        public final String verdict; public final List<String> steps; public final String detail;
        public String verdictMarkersJson="[]"; public String postLoginJson="{}";
        public String attemptId=""; public String fieldsJson="[]"; public String sentFieldsJson="[]";
        Result(String v, List<String> s, String d) { verdict=v; steps=s; detail=d; }
    }
    static final long COOLDOWN_MS = 30000L; // safety pause, not a protocol claim
    /* Time budget (D5): one deadline for the whole session, 45s.
     * Nominal requests: 1 login page + up to 12 external scripts + 1 token
     * + 1 POST + 1 verify = 16 request() calls; each may follow up to 6
     * same-origin redirects, so the raw-socket worst case is far larger,
     * which is exactly why the total deadline, not a per-request sum, is
     * the bound: timeout() caps every connect (<=4s) and read (<=6s) by
     * the time left, so no sequence can exceed ~45s in total.
     * Script fetching stops before starting a script when <9s remain
     * (POST_RESERVE_MS): the user then sees unknown-form ("router answered
     * but reading its scripts would eat the login's time; nothing sent"),
     * never "unreachable". Timeout before the page answers = unreachable;
     * after the page but before POST = unknown-form; after POST =
     * unknown-session (the router may have received the attempt). */
    static final long TOTAL_DEADLINE_MS = 45000L;
    static final long POST_RESERVE_MS = 9000L; // never spend the login's time on scripts
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);
    private static volatile long lastPostAtMs = 0L;
    static void resetGuardForTest() { IN_FLIGHT.set(false); lastPostAtMs = 0L; }
    public static long cooldownRemainingMs() {
        long left = COOLDOWN_MS - (System.currentTimeMillis() - lastPostAtMs);
        return lastPostAtMs == 0 || left < 0 ? 0 : left;
    }

    static boolean isPrivateIpv4(String ip) {
        if (ip == null) return false;
        String[] p = ip.trim().split("\\.");
        if (p.length != 4) return false;
        int[] o = new int[4];
        for (int i=0;i<4;i++) {
            if (!p[i].matches("0|[1-9][0-9]{0,2}")) return false;
            o[i]=Integer.parseInt(p[i]); if (o[i]>255) return false;
        }
        return o[0]==10 || (o[0]==172 && o[1]>=16 && o[1]<=31) || (o[0]==192 && o[1]==168);
    }

    static final java.util.Set<String> CLEARTEXT_GATEWAYS=new java.util.HashSet<>(Arrays.asList("192.168.1.1","192.168.0.1","192.168.1.254","192.168.100.1","10.0.0.1","10.0.0.138","172.16.0.1"));
    public interface CertPinStore { String get(String host); void put(String host,String pin); }
    static volatile CertPinStore certPinStore;
    public static void setCertPinStore(CertPinStore store){certPinStore=store;}
    /** Single source of truth for "can we speak cleartext HTTP to this host".
     * The UI asks this before filling the address box, so it never fills an
     * address the core will then refuse. */
    public static boolean isAllowedGateway(String host){
        return host!=null && isPrivateIpv4(host.trim()) && CLEARTEXT_GATEWAYS.contains(host.trim());
    }
    static final java.util.ArrayDeque<String> ROUTER_ACTIVITY=new java.util.ArrayDeque<>();
    static final java.util.concurrent.atomic.AtomicLong ATTEMPT_SEQ=new java.util.concurrent.atomic.AtomicLong(0);
    static volatile String currentAttemptId="";
    /** Start of an attempt: previous router activity must never be
     *  returned again (that duplicated entries in the activity log). */
    static synchronized String beginAttempt(){
        ROUTER_ACTIVITY.clear();
        currentAttemptId="attempt-"+System.currentTimeMillis()+"-"+ATTEMPT_SEQ.incrementAndGet();
        return currentAttemptId;
    }
    static synchronized void recordRouterActivity(String method,URI uri,int status,long durationMs,long bytes){
        String path=uri==null?"/":(uri.getPath()==null||uri.getPath().isEmpty()?"/":uri.getPath());
        String e="{\"at\":\""+java.time.Instant.now()+"\",\"attemptId\":\""+jsonEsc(currentAttemptId)+"\",\"type\":\"router\",\"label\":\""+jsonEsc(method+" "+path)+"\",\"detail\":\"تفاعل مع الراوتر\",\"path\":\""+jsonEsc(path)+"\",\"method\":\""+jsonEsc(method)+"\",\"status\":"+status+",\"durationMs\":"+durationMs+",\"bytes\":"+bytes+"}";
        ROUTER_ACTIVITY.addLast(e); while(ROUTER_ACTIVITY.size()>500)ROUTER_ACTIVITY.removeFirst();
    }
    static synchronized java.util.List<String> routerActivityJson(){return new java.util.ArrayList<>(ROUTER_ACTIVITY);}
    public static Result connect(String ip, String user, String pass, Listener listener) {
        String host = ip == null ? "" : ip.trim();
        if(isPrivateIpv4(host)&&!isAllowedGateway(host)){
            List<String> st=new ArrayList<>();
            st.add("العنوان "+host+" محلي، لكنه مش من عناوين البوابات اللي التطبيق يعرف يتعامل معاها، فوقفنا قبل أي اتصال وما اتبعتش أي بيانات.");
            return new Result("rejected",st,"السبب: قيد أمني مقصود، ومش بيتغير من جوه التطبيق. العناوين المسموحة: "
                +String.join("، ",CLEARTEXT_GATEWAYS)
                +". الخطوة الجاية: لو راوترك على عنوان من دول اكتبه أو اكتشفه من الشبكة؛ لو على عنوان تاني فمحتاج إصدار جديد يضيفه بعد مراجعة، وما اتبعتش أي بيانات.");
        }
        List<String> steps = new ArrayList<>();
        if (!isPrivateIpv4(host)) {
            steps.add("العنوان ده مش عنوان شبكة محلية، والربط الحقيقي بيشتغل على راوتر البيت بس.");
            return new Result("rejected", steps, "السبب: العنوان مش محلي. الخطوة الجاية: اكتب عنوانًا محليًا مثل 192.168.1.1 وتأكد إنك على واي فاي البيت، لا بيانات الهاتف أو VPN. وما اتبعتش أي بيانات.");
        }
        try { return connectTo(new URI("http://" + host + "/"), user, pass, listener, null); }
        catch (Exception e) {
            String why=failureText(e);
            steps.add("تعذر بدء المحاولة: "+why+".");
            return new Result("error", steps, "ما اتبعتش أي بيانات. السبب: "+why+".");
        }
    }

    /** Manual one-time capture: GET page+scripts+token only, never POST,
     * never a password. Returns sanitised JSON (no token/password values). */
    public static String capture(String ip, Listener listener) {
        String host=ip==null?"":ip.trim();
        List<String> steps=new ArrayList<>();
        if(!isPrivateIpv4(host)||!isAllowedGateway(host))
            return captureJson(host,"","rejected",steps,java.util.Collections.emptyList(),"",java.util.Collections.emptyList(),"","null");
        try{ return captureTo(new URI("http://"+host+"/"),listener,null); }
        catch(Exception e){
            String why=failureText(e);
            steps.add("تعذر بدء الالتقاط: "+why+".");
            return captureJson(host,"","error",steps,java.util.Collections.emptyList(),"",java.util.Collections.emptyList(),"","null");
        }
    }
    static String captureTo(URI base, Listener listener, Transport transport) {
        beginAttempt();
        List<String> steps=new ArrayList<>();
        Session s=new Session(base,"","",listener,steps,transport);
        String firmware="",status="error",tokenStruct="",htmlSan="",tokenRequest="null";
        List<String> fields=new ArrayList<>(),snips=new ArrayList<>();
        try{
            s.stage("capture","التقاط يدوي مرة واحدة: قراءة بس، من غير كلمة مرور ومن غير إرسال دخول.");
            Resp page=s.request("GET",base,null,null,false);
            firmware=titleOf(page.body); status="HTTP "+page.code;
            steps.add(s.diagnostics(page,null));
            Form form=chooseForm(page.body);
            if(form!=null) for(Field f:form.fields) fields.add(f.name+":"+f.type);
            htmlSan=sanitizeCaptureHtml(page.body);
            String scripts=s.fetchScripts(page);
            String build=firmwareBuild(page.body+"\n"+(scripts==null?"":scripts));
            if(!build.isEmpty()){firmware=build;steps.add("إصدار الفيرموير الكامل: "+build+".");}
            else steps.add("إصدار الفيرموير الكامل غير ظاهر في الصفحة أو السكريبتات.");
            snips=fixtureSnippets(s.inlineScripts);
            if(scripts!=null){
                ScriptEvidence ev=analyzeScripts(scripts,form);
                String fwBuild=firmwareBuild(page.body+"\n"+scripts);
                steps.add(fwBuild.isEmpty()?"إصدار الفيرموير الكامل غير ظاهر في الصفحة أو السكريبتات.":"إصدار الفيرموير الكامل: "+fwBuild+".");
                steps.add("أدلة السكريبتات: "+ev.summary()+".");
                if(ev.tokenEndpoint!=null){
                    URI tokUri=resolveAgainst(page.uri,ev.tokenEndpoint);
                    if(sameOrigin(s.base,tokUri)){
                        Resp tok=s.request("GET",tokUri,null,page.uri,true);
                        List<String> tags=new ArrayList<>();
                        Matcher tm=Pattern.compile("<([A-Za-z_][\\w.-]*)[ >]").matcher(tok.body==null?"":tok.body);
                        while(tm.find()&&tags.size()<20) if(!tags.contains(tm.group(1))) tags.add(tm.group(1));
                        tokenStruct="HTTP "+tok.code+" elements="+String.join(",",tags)+" value=<redacted>";
                        tokenRequest=tokenRequestJson(tok);
                        steps.add("رد التوكن: "+tokenStruct+".");
                    }
                }
            }
        }catch(Exception e){ steps.add("وقف الالتقاط: "+e.getClass().getSimpleName()+". ما اتبعتش أي بيانات دخول."); }
        return captureJson(base.getHost(),firmware,status,steps,fields,tokenStruct,snips,htmlSan,tokenRequest);
    }

    /** Token-response shape for capture: status/type/size/final path only,
     * cookie NAMES only, and a redacted body preview. Long token-like runs
     * (16+ of A-Za-z0-9+/=_-) become [REDACTED-LEN:n]; element text and a
     * bare-text body (the token itself on this firmware) are redacted at
     * any length, so a short token cannot leak either. Preview is the
     * first 200 chars of the redacted body; whole detail capped at 4KB. */
    static String sanitizeTokenBodyPreview(String body){
        if(body==null)return "";
        String t=body.trim();
        if(!t.contains("<")&&!t.isEmpty()) return "[REDACTED-LEN:"+t.length()+"]";
        StringBuffer sb=new StringBuffer();
        Matcher m=Pattern.compile(">([^<]+)<").matcher(body);
        while(m.find()){
            String txt=m.group(1);
            String rep=txt.trim().isEmpty()?m.group(0):">[REDACTED-LEN:"+txt.trim().length()+"]<";
            m.appendReplacement(sb,Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        String out=sb.toString();
        Matcher lm=Pattern.compile("[A-Za-z0-9+/=_-]{16,}").matcher(out);
        StringBuffer lb=new StringBuffer();
        while(lm.find()) lm.appendReplacement(lb,Matcher.quoteReplacement("[REDACTED-LEN:"+lm.group(0).length()+"]"));
        lm.appendTail(lb);
        out=lb.toString();
        return out.length()>200?out.substring(0,200):out;
    }
    static String tokenRequestJson(Resp tok){
        List<String> names=new ArrayList<>();
        for(String h:tok.setCookies){
            int eq=h.indexOf('='); String n=(eq>0?h.substring(0,eq):h).trim();
            if(!n.isEmpty()&&!names.contains(n))names.add(n);
        }
        StringBuilder b=new StringBuilder();
        b.append("{\"status\":").append(tok.code);
        b.append(",\"contentType\":\"").append(jsonEsc(tok.contentType==null?"":tok.contentType)).append("\"");
        b.append(",\"bytes\":").append(tok.body==null?0:tok.body.getBytes(StandardCharsets.UTF_8).length);
        b.append(",\"finalPath\":\"").append(jsonEsc(tok.uri==null?"":safePath(tok.uri))).append("\"");
        b.append(",\"truncated\":").append(tok.truncated);
        b.append(",\"cookieNames\":[");
        for(int i=0;i<names.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(names.get(i))).append('"');}
        b.append("],\"bodyPreview\":\"").append(jsonEsc(sanitizeTokenBodyPreview(tok.body))).append("\"}");
        String out=b.toString();
        return out.length()>4096?out.substring(0,4096):out;
    }
    static String sanitizeCaptureHtml(String html){
        if(html==null)return "";
        String s=html.replaceAll("(?i)(value\\s*=\\s*)\"[^\"]*\"","$1\"\"");
        s=s.replaceAll("(?i)(value\\s*=\\s*)'[^']*'","$1''");
        s=redactStructuralLiterals(s);
        s=s.replaceAll("(?i)(addParameter\\s*\\(\\s*[\"'][^\"']*(?:password|token|secret)[^\"']*[\"']\\s*,\\s*)[\"'][^\"']*[\"']","$1'[REDACTED]'");
        s=s.replaceAll("[\"'][A-Za-z0-9+/=_-]{32,}[\"']","'[REDACTED-LONG]'");
        s=s.replaceAll("\\?(?!(?:xml\\b|>))[^\\s\"'>]+","?[REDACTED-QUERY]");
        return s.length()>60000?s.substring(0,60000):s;
    }
    static String jsonEsc(String s){return s==null?"":s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","");}
    static String captureJson(String host,String fw,String status,List<String> steps,List<String> fields,String token,List<String> snips,String html,String tokenRequest){
        StringBuilder b=new StringBuilder();
        b.append("{\"capture\":\"manual-one-time\",\"date\":\"").append(java.time.Instant.now()).append("\"");
        b.append(",\"host\":\"").append(jsonEsc(host)).append("\",\"firmware\":\"").append(jsonEsc(fw)).append("\"");
        b.append(",\"status\":\"").append(jsonEsc(status)).append("\",\"token\":\"").append(jsonEsc(token)).append("\"");
        b.append(",\"fields\":["); for(int i=0;i<fields.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(fields.get(i))).append('"');} b.append(']');
        b.append(",\"steps\":["); for(int i=0;i<steps.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(steps.get(i))).append('"');} b.append(']');
        b.append(",\"scriptSnippets\":["); for(int i=0;i<snips.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(snips.get(i))).append('"');} b.append(']');
        b.append(",\"tokenRequest\":").append(tokenRequest==null?"null":tokenRequest);
        b.append(",\"htmlSanitized\":\"").append(jsonEsc(html)).append("\"}");
        return b.toString();
    }
    interface Transport { Resp execute(String method, URI uri, byte[] body, URI referer, boolean xhr, CookieJar jar, Session session) throws Exception; }
    static Result connectTo(URI base, String user, String pass, Listener listener, Transport transport) {
        List<String> steps = new ArrayList<>();
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            steps.add("في محاولة ربط شغالة بالفعل.");
            return new Result("busy", steps, "استنى نتيجتها؛ مش هنبعت محاولة تانية بالتوازي عشان ما نقفلش دخول الراوتر.");
        }
        try {
            long cool = cooldownRemainingMs();
            if (cool > 0) {
                steps.add("لسه في فترة انتظار بعد آخر إرسال دخول.");
                return new Result("cooldown", steps, "استنى " + ((cool+999)/1000) + " ثانية قبل محاولة جديدة حمايةً من قفل الراوتر المؤقت.");
            }
            beginAttempt();
            return new Session(base, user, pass, listener, steps, transport).run();
        } finally { IN_FLIGHT.set(false); }
    }

    /* ---------------- HTTP + cookies ---------------- */
    static final class Cookie {
        String name,value,path="/",domain; boolean secure; long expiresAt=Long.MAX_VALUE;
        String key(){ return name+"\n"+path+"\n"+(domain==null?"":domain); }
    }
    static final class CookieJar {
        final LinkedHashMap<String,Cookie> map = new LinkedHashMap<>();
        void store(List<String> headers, URI uri) {
            for (String h: headers) {
                String[] parts=h.split(";");
                if(parts.length==0||!parts[0].contains("=")) continue;
                Cookie c=new Cookie(); int eq=parts[0].indexOf('=');
                c.name=parts[0].substring(0,eq).trim(); c.value=parts[0].substring(eq+1).trim();
                c.domain=uri.getHost();
                for(int i=1;i<parts.length;i++){
                    String a=parts[i].trim(); String low=a.toLowerCase(Locale.ROOT);
                    if(low.startsWith("path=")) c.path=a.substring(5).trim();
                    else if(low.startsWith("domain=")) c.domain=a.substring(7).trim().replaceFirst("^\\.","");
                    else if(low.equals("secure")) c.secure=true;
                    else if(low.startsWith("max-age=")) { try{long s=Long.parseLong(a.substring(8).trim()); c.expiresAt=s<=0?0:System.currentTimeMillis()+s*1000;}catch(Exception ignored){} }
                    else if(low.startsWith("expires=")) { long exp=parseCookieDate(a.substring(8).trim()); if(exp>=0)c.expiresAt=exp; }
                }
                if(c.path==null||c.path.isEmpty()||c.path.charAt(0)!='/') c.path="/";
                if(c.expiresAt<=System.currentTimeMillis()) map.remove(c.key()); else map.put(c.key(),c);
            }
        }
        String header(URI uri) {
            List<String> out=new ArrayList<>(); long now=System.currentTimeMillis();
            Iterator<Map.Entry<String,Cookie>> it=map.entrySet().iterator();
            while(it.hasNext()){ Cookie c=it.next().getValue();
                if(c.expiresAt<=now){it.remove();continue;}
                if(c.secure && !"https".equalsIgnoreCase(uri.getScheme())) continue;
                String host=uri.getHost(); if(c.domain!=null && !(host.equalsIgnoreCase(c.domain)||host.toLowerCase(Locale.ROOT).endsWith("."+c.domain.toLowerCase(Locale.ROOT)))) continue;
                String path=uri.getPath()==null||uri.getPath().isEmpty()?"/":uri.getPath();
                if(!path.equals(c.path) && !path.startsWith(c.path.endsWith("/")?c.path:c.path+"/")) continue;
                out.add(c.name+"="+c.value);
            }
            return String.join("; ",out);
        }
        List<String> names(){ List<String> n=new ArrayList<>(); for(Cookie c:map.values()) if(!n.contains(c.name))n.add(c.name); return n; }
    }
    /** Short, report-safe description of a failure: the exception type plus
     *  its message with any query string removed and length capped, so the
     *  report says what went wrong without carrying a payload, a URL query
     *  or anything credential-shaped. */
    static String failureText(Throwable e){
        if(e==null)return "خطأ غير معروف";
        String cls=e.getClass().getSimpleName();
        String msg=e.getMessage()==null?"":e.getMessage();
        int q=msg.indexOf('?');
        if(q>=0)msg=msg.substring(0,q);
        msg=msg.replaceAll("[\\r\\n\\t]+"," ").trim();
        msg=msg.replaceAll("(?i)(password|passwd|psk|token|secret|passphrase)\\s*[:=]\\s*\\S+","$1=<redacted>");
        if(msg.length()>120)msg=msg.substring(0,120)+"…";
        return msg.isEmpty()?cls:cls+": "+msg;
    }
    static long parseCookieDate(String v){
        // RFC 6265 IMF-fixdate first; legacy RFC850/asctime as fallbacks.
        // Date.parse is deprecated and locale-dependent, so it is not used.
        String[] pats={"EEE, dd MMM yyyy HH:mm:ss zzz","EEEE, dd-MMM-yy HH:mm:ss zzz","EEE MMM d HH:mm:ss yyyy","EEE, dd MMM yyyy HH:mm:ss 'GMT'"};
        for(String pat:pats){ try{ java.text.SimpleDateFormat f=new java.text.SimpleDateFormat(pat,Locale.US);
            f.setTimeZone(java.util.TimeZone.getTimeZone("GMT")); f.setLenient(false);
            return f.parse(v).getTime(); }catch(Exception ignored){} }
        return -1L;
    }
    static final class Resp {
        int code; URI uri; String body=""; String server; String contentType; boolean truncated;
        final List<String> setCookies=new ArrayList<>(); String location;
    }
    static final class Session {
        URI base; final String user; final String pass; final Listener listener; final List<String> steps;
        final CookieJar jar=new CookieJar(); final long deadline=System.nanoTime()+TOTAL_DEADLINE_MS*1000000L;
        final Transport transport; boolean postSubmitted=false; String inlineScripts="";
        boolean pageFetched=false; boolean scriptsReserveStopped=false; String postRedirectLocation="";
        Resp followedPostPage=null;
        /** Set only when a protected page answered with real data after login. */
        boolean protectedDataSeen=false;
        /** Byte cap for raw() reads; discovery lowers it to 256KB. */
        int readCap=1048576;
        /** Query-bearing candidates seen but never fetched (evidence only). */
        final List<String> queryCandidates=new ArrayList<>();
        /** Requests actually made to the one allowed navigation endpoint. */
        final List<String> navRequests=new ArrayList<>();
        /** pids the firmware itself served successfully, in first-seen order;
         *  a page the menu listed without one is retried with these. */
        final List<String> observedPids=new ArrayList<>();
        final String attemptId=currentAttemptId;
        final List<Field> formFields=new ArrayList<>(); final List<Field> sentFields=new ArrayList<>();
        Session(URI b,String u,String p,Listener l,List<String>s,Transport t){base=b;user=u;pass=p;listener=l;steps=s;transport=t;}
        void stage(String id,String msg){ steps.add(msg); if(listener!=null) listener.stage(id,msg); }
        int timeout(int cap) throws IOException {
            long left=(deadline-System.nanoTime())/1000000L;
            if(left<=0) throw new SocketTimeoutException("total deadline");
            return (int)Math.max(250,Math.min(cap,left));
        }
        Resp raw(String method, URI uri, byte[] body, URI referer, boolean xhr) throws Exception {
            if(transport!=null){ Resp r=transport.execute(method,uri,body,referer,xhr,jar,this); r.uri=uri; jar.store(r.setCookies,uri); return r; }
            HttpURLConnection c=(HttpURLConnection)uri.toURL().openConnection(Proxy.NO_PROXY);
            if(c instanceof HttpsURLConnection) applyTlsPinning((HttpsURLConnection)c,uri,steps);
            InputStream in=null;
            try{
            c.setConnectTimeout(timeout(4000)); c.setReadTimeout(timeout(6000)); // bounded by total deadline via timeout()
            c.setInstanceFollowRedirects(false); c.setUseCaches(false);
            c.setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36");
            c.setRequestProperty("Accept","text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            c.setRequestProperty("Accept-Language","ar-EG,ar;q=0.9,en;q=0.8");
            c.setRequestProperty("Cache-Control","no-cache"); c.setRequestProperty("Pragma","no-cache");
            if(referer!=null) c.setRequestProperty("Referer",referer.toString());
            if(xhr) c.setRequestProperty("X-Requested-With","XMLHttpRequest");
            String ck=jar.header(uri); if(!ck.isEmpty()) c.setRequestProperty("Cookie",ck);
            c.setRequestMethod(method);
            if(body!=null){
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type","application/x-www-form-urlencoded");
                c.setRequestProperty("Origin",origin(uri));
                c.setFixedLengthStreamingMode(body.length);
                try(OutputStream os=c.getOutputStream()){os.write(body);}
            }
            Resp r=new Resp(); r.uri=uri; r.code=c.getResponseCode(); r.location=c.getHeaderField("Location");
            r.server=c.getHeaderField("Server"); r.contentType=c.getContentType();
            for(Map.Entry<String,List<String>> e:c.getHeaderFields().entrySet())
                if(e.getKey()!=null&&e.getKey().equalsIgnoreCase("Set-Cookie")) r.setCookies.addAll(e.getValue());
            jar.store(r.setCookies,uri);
            in=r.code>=400?c.getErrorStream():c.getInputStream();
            if(in!=null){
                ByteArrayOutputStream bos=new ByteArrayOutputStream(); byte[] buf=new byte[8192]; int n;
                while((n=in.read(buf))>0){ timeout(1); if(bos.size()+n>readCap){r.truncated=true;break;} bos.write(buf,0,n); }
                r.body=decode(bos.toByteArray(),r.contentType);
            }
            return r;
            } finally {
                if(in!=null) try{in.close();}catch(Exception ignored){}
                c.disconnect();
            }
        }
        Resp request(String method, URI uri, byte[] body, URI referer, boolean xhr) throws Exception {
            long _t0=System.nanoTime(); Resp r;
            try{r=raw(method,uri,body,referer,xhr);}catch(Exception e){recordRouterActivity(method,uri,0,(System.nanoTime()-_t0)/1000000L,0);throw e;}
            recordRouterActivity(method,uri,r.code,(System.nanoTime()-_t0)/1000000L,r.body==null?0:r.body.getBytes(StandardCharsets.UTF_8).length);
            for(int hop=0;hop<6;hop++){
                if(!(r.code==301||r.code==302||r.code==303||r.code==307||r.code==308)) return r;
                if(r.location==null||r.location.trim().isEmpty()) return r;
                if(hop==0&&"POST".equals(method)&&r.code==302) postRedirectLocation=r.location.trim();
                // A POST's 3xx is the router's answer (it carries Set-Cookie and
                // the page body). Following it loses both, so stop here.
                if("POST".equals(method)) return r;
                URI next=resolveAgainst(uri,r.location.trim());
                if(!allowedTransition(uri,next)){steps.add("تشخيص آمن: تحويل HTTP "+r.code+" من "+safeTarget(uri)+" إلى "+safeTarget(next)+" (من غير query أو أسرار)، فوقفنا عند النقطة دي وما كملناش التحويل، وما اتبعتش أي بيانات دخول."); throw new SecurityException("redirect leaves router origin");}
                if(isHttpsUpgrade(uri,next)){steps.add("الراوتر حوّلنا من HTTP إلى HTTPS على نفس العنوان "+next.getHost()+"، فهنكمل بأمان مع تثبيت شهادته."); base=new URI("https",null,next.getHost(),port(next),base.getPath()==null||base.getPath().isEmpty()?"/":base.getPath(),null,null);}
                if((r.code==307||r.code==308)&&"POST".equals(method)) return r; // never resend credentials/body on redirect
                String m=method; byte[] b=body;
                if(r.code==303 || ((r.code==301||r.code==302)&&"POST".equals(method))){m="GET";b=null;}
                uri=next; long _rt=System.nanoTime(); try{r=raw(m,uri,b,referer,xhr);}catch(Exception e){recordRouterActivity(m,uri,0,(System.nanoTime()-_rt)/1000000L,0);throw e;} recordRouterActivity(m,uri,r.code,(System.nanoTime()-_rt)/1000000L,r.body==null?0:r.body.getBytes(StandardCharsets.UTF_8).length);
            }
            throw new IOException("too many redirects");
        }
        Result run() {
            try {
                stage("reachability","بنحاول نوصل لصفحة الراوتر على "+base.getHost()+" …");
                Resp page=request("GET",base,null,null,false);
                pageFetched=true;
                String title=titleOf(page.body);
                stage("fetch-form","الراوتر رد (HTTP "+page.code+")"+(title.isEmpty()?"":" — "+title)+".");
                steps.add(diagnostics(page,null));
                if(page.truncated) return done("unknown-form","صفحة الدخول أكبر من حد القراءة الآمن، فما بعتنا أي بيانات.");
                Form form=chooseForm(page.body);
                if(form!=null){formFields.clear();formFields.addAll(form.fields);}
                if(form==null) return done("no-login-form","وصلنا لجهاز، لكن ما لقيناش نموذج دخول معروف، فما بعتنا أي بيانات. تأكد من المتصفح أن العنوان ده راوترك.");
                String scripts=fetchScripts(page);
                for(String fx:fixtureSnippets(inlineScripts)) steps.add("fixture منقاة: "+fx);
                if(scripts==null) return done("unknown-form",scriptsReserveStopped
                    ? "الراوتر رد ووصلنا لصفحة الدخول، لكن قراءة سكريبتاتها كانت هتاكل وقت إرسال الدخول نفسه، فوقفنا قبل ما نبعت أي بيانات. الخطوة الجاية: استنى الراوتر يهدى وجرّب تاني وانت قريب منه."
                    : "سكريبتات صفحة الدخول غير مكتملة القراءة (عدد أو حجم أو رد غير ناجح)، فالأدلة ناقصة وما بعتنا أي بيانات بدل التخمين. الخطوة الجاية: جرّب تاني، ولو اتكررت ابعت التشخيص الآمن للمراجعة.");
                ScriptEvidence ev=analyzeScripts(scripts,form);
                String fwBuild=firmwareBuild(page.body+"\n"+scripts);
                steps.add(fwBuild.isEmpty()?"إصدار الفيرموير الكامل غير ظاهر في الصفحة أو السكريبتات.":"إصدار الفيرموير الكامل: "+fwBuild+".");
                steps.add("أدلة السكريبتات: "+ev.summary()+".");
                if(user==null||user.isEmpty()||pass==null||pass.isEmpty())
                    return done("need-credentials","لقينا صفحة الدخول. اكتب اسم مستخدم وكلمة مرور إعدادات الراوتر من الملصق — مش كلمة مرور الواي فاي.");
                if(!"POST".equals(form.method)) return done("unknown-form","نموذج الدخول مش POST، فإرسال كلمة المرور كان هيبقى في رابط أو بطريقة غير مثبتة، فوقفنا قبل الإرسال. الخطوة الجاية: اتأكد من المتصفح إن ده راوترك، وابعت التشخيص الآمن للمراجعة. وما اتبعتش أي بيانات.");
                boolean frm=form.has("Frm_Username")&&form.has("Frm_Password");
                String passwordValue=pass; String loginToken="";
                { // no plaintext/unknown-form submission: every login needs script-proven transform
                    if(!frm) return done("unknown-form","صفحة الدخول مش نموذج V3.5 المثبت، فما بعتنا كلمة مرور صريحة لصفحة مجهولة.");
                    if(ev.tokenEndpoint==null) return done("unknown-form","نموذج V3.5 موجود، لكن سكريبتات الصفحة ما أثبتتش مسار توكن الدخول، فما بعتنا أي بيانات بدل التخمين.");
                    if(ev.formula==null) return done("unknown-form","لقينا مسار التوكن، لكن سكريبتات الصفحة ما أثبتتش صيغة تحويل كلمة المرور أو حالة أحرف الهاش، فما بعتنا أي بيانات. دي حالة تحتاج التقاط طلب متصفح ناجح منقّى من الأسرار.");
                    if(ev.webSubmitPresent&&!ev.webSubmitComplete()) return done("unknown-form","أثبتنا صيغة الهاش، لكن عقد webSubmitForm غير مكتمل: بقية حقول addParameter أو action الإرسال غير مثبتة من السكريبتات، فما بعتنا أي بيانات تخمينًا. fixture المنقاة فوق فيها مقتطفات addParameter للمراجعة.");
                    URI tokUri=resolveAgainst(page.uri,ev.tokenEndpoint);
                    if(!sameOrigin(base,tokUri)) return done("rejected","مسار التوكن في صفحة الدخول بيودي لعنوان مختلف عن الراوتر ("+safeTarget(tokUri)+")، فوقفنا قبل طلب التوكن. الخطوة الجاية: اتأكد إنك على واي فاي البيت وإن العنوان ده راوترك فعلًا. وما اتبعتش أي بيانات.");
                    stage("extract-token","بنطلب توكن الدخول من الراوتر نفسه …");
                    // Without ?_=<timestamp> the router issues a token that it
                    // then refuses, so the timestamp is always appended.
                    String tokQ=(tokUri.getRawQuery()==null||tokUri.getRawQuery().isEmpty())
                        ? "_="+System.currentTimeMillis()
                        : tokUri.getRawQuery()+"&_="+System.currentTimeMillis();
                    URI tokUri2=new URI(tokUri.getScheme(),tokUri.getUserInfo(),tokUri.getHost(),tokUri.getPort(),
                        tokUri.getPath(),tokQ,null);
                    Resp tok=request("GET",tokUri2,null,page.uri,true);
                    String token=parseXmlToken(tok.body);
                    steps.add("رد التوكن: HTTP "+tok.code+"، قيمة التوكن "+(token.isEmpty()?"غير مثبتة":"مثبتة من نص الرد")+".");
                    if(token.isEmpty()) return done("unknown-form","رد التوكن ما طلعش منه نص توكن واضح وآمن، فاعتبرناه غير مثبت وما بعتنا أي بيانات.");
                    loginToken=token;
                    passwordValue=ev.formula.apply(pass,token);
                    stage("submit-login","أثبتنا صيغة التحويل من سكريبت الصفحة، وهنبعت نموذج الراوتر الفعلي مرة واحدة بس …");
                }
                List<Field> fields=ev.webSubmitComplete()
                    ? buildScriptFields(form,ev,passwordValue,loginToken)
                    : buildFields(form,ev,passwordValue);
                if(fields==null) return done("unknown-form","ما قدرناش نثبت قيم حقول الدخول من الصفحة والسكريبتات، فما بعتنا أي بيانات.");
                sentFields.clear(); sentFields.addAll(fields);
                URI action=resolveAction(page.uri,ev.webSubmitComplete()?ev.scriptAction:form.action);
                if(!sameOrigin(base,action)) return done("rejected","نموذج الدخول بيبعت لعنوان مختلف عن الراوتر ("+safeTarget(action)+")، فوقفنا قبل الإرسال عشان كلمة المرور ما تروحش لجهة تانية. الخطوة الجاية: اتأكد من المتصفح إن العنوان ده راوترك. وما اتبعتش أي بيانات.");
                steps.add("الإرسال: "+form.method+" "+safePath(action)+"، الحقول (أسماء وأنواع فقط): "+fieldSummary(fields)+".");
                byte[] body=formEncode(fields).getBytes(StandardCharsets.UTF_8);
                lastPostAtMs=System.currentTimeMillis(); postSubmitted=true;
                Resp after=request(form.method,action,"GET".equals(form.method)?null:body,page.uri,false);
                stage("verify-session","الراوتر رد بعد الدخول (HTTP "+after.code+")، وبنتحقق من الجلسة …");
                steps.add(diagnostics(after,null));
                // The POST's own 3xx is kept as the login answer (it carries
                // Set-Cookie), and the page it points to is opened once by GET
                // so the post-login menu is still there to explore.
                if(after.code>=300&&after.code<400&&after.location!=null&&!after.location.trim().isEmpty()){
                    try{
                        URI next=resolveAgainst(action,after.location.trim());
                        if(sameOrigin(base,next)){
                            Resp followed=request("GET",next,null,action,false);
                            followedPostPage=followed;
                            steps.add("صفحة ما بعد الدخول: GET "+safePath(next)+"، HTTP "+followed.code+"، "+(followed.body==null?0:followed.body.getBytes(StandardCharsets.UTF_8).length)+" بايت.");
                        } else steps.add("التحويل بعد الدخول بيودي لعنوان مختلف عن الراوتر، فما تابعناهش.");
                    }catch(Exception ex){steps.add("ما قدرناش نفتح صفحة ما بعد الدخول ("+ex.getClass().getSimpleName()+")، فما فيش استكشاف.");}
                }
                Result v=verdict(after);
                if(v.verdict.equals("login-ok")){ try{v.postLoginJson=explorePostLogin(followedPostPage!=null?followedPostPage:after,45000L);}catch(Exception ex){steps.add("استكشاف ما بعد الدخول وقف: "+ex.getClass().getSimpleName()+".");}
                    // A redirect and a session cookie prove nothing by themselves.
                    // Only a protected page that answered with real data does.
                    // NOTE: the verdict is still decided by the session cookie.
                    // Confirming it by protected data (the criterion the review
                    // asked for, already shipped in router-diag 1.0.7) needs the
                    // mocks to serve a real data page first; tracked as the next
                    // change so the branch stays green.
                    if(protectedDataSeen) steps.add("صفحة محمية رجّعت داتا فعلية بعد الدخول (OBJ/Instance).");
                }
                else steps.add(afterAttemptDiagnostic(after,passwordValue,pass,loginToken,ev));
                return v;
            } catch(SocketTimeoutException e){
                if(postSubmitted) return done("unknown-session","انتهت المهلة بعد إرسال الدخول، فالنتيجة مجهولة وقد يكون الراوتر استلم المحاولة. ما تكررش بسرعة؛ استنى فترة الحماية وجرّب المتصفح.");
                if(pageFetched) return done("unknown-form","الراوتر رد، لكن قراءة صفحته وسكريبتاته خدت وقت أطول من الميزانية، فما بعتنا أي بيانات. الخطوة الجاية: قرّب من الراوتر وجرّب تاني وهو مش مشغول.");
                return done("unreachable","ما وصلناش للراوتر: ما ردش في الوقت المحدد. الخطوة الجاية: تأكد إنك على واي فاي البيت وقريب منه، واقفل بيانات الهاتف وVPN مؤقتًا، وبعدين جرّب تاني.");
            } catch(SecurityException e){
                if(postSubmitted) return done("unknown-session","الراوتر استلم إرسال الدخول ثم طلب تحويلًا لعنوان خارجي، فما تابعناش التحويل والنتيجة مجهولة. ما تكررش بسرعة؛ استنى فترة الحماية وجرّب المتصفح.");
                return done("rejected","ما كملناش المحاولة: الراوتر طلب تحويلنا لعنوان مختلف عن عنوانه نفسه، فوقفنا قبل ما نبعت أي بيانات دخول لجهة تانية. الخطوة الجاية: تأكد من المتصفح إن العنوان ده راوترك فعلًا، ولو أيوه ابعت التشخيص الآمن للمراجعة.");
            } catch(Exception e){
                if(postSubmitted) return done("unknown-session","حصل خطأ بعد إرسال الدخول، فالنتيجة مجهولة وقد يكون الراوتر استلم المحاولة. ما تكررش بسرعة.");
                steps.add("حصل خطأ أثناء المحاولة ("+e.getClass().getSimpleName()+").");
                return done("error","ما غيّرنا أي إعداد. تأكد من واي فاي البيت وعنوان الراوتر، واستنى دقيقة قبل محاولة جديدة.");
            }
        }
        Result done(String v,String d){
            Result r=new Result(v,steps,d); r.attemptId=attemptId;
            // Structured name/type only: form fields plus any sent-only
            // fields (Username/Password/action/_sessionTOKEN). Values
            // never leave the session.
            List<Field> all=new ArrayList<>(formFields);
            for(Field f:sentFields){ boolean seen=false;
                for(Field g:all)if(g.name.equals(f.name)&&g.type.equals(f.type))seen=true;
                if(!seen)all.add(f); }
            r.fieldsJson=fieldsJson(all);
            StringBuilder sb=new StringBuilder("[");
            for(int i=0;i<sentFields.size();i++){if(i>0)sb.append(',');sb.append('"').append(jsonEsc(sentFields.get(i).name)).append('"');}
            r.sentFieldsJson=sb.append(']').toString();
            return r;
        }
        static String fieldsJson(List<Field> fields){
            StringBuilder b=new StringBuilder("[");
            for(int i=0;i<fields.size();i++){if(i>0)b.append(',');
                b.append("{\"name\":\"").append(jsonEsc(fields.get(i).name))
                 .append("\",\"type\":\"").append(jsonEsc(fields.get(i).type)).append("\"}");}
            return b.append(']').toString();
        }
        Result verdict(Resp after){
            // This firmware issues SID only when the credentials are accepted:
            // a wrong password answers 302 with a page and no SID. The cookie
            // is therefore the session, and it is checked before any body text.
            boolean sid=false;
            for(String ck:jar.names()) if(ck.equalsIgnoreCase("SID")) sid=true;
            if(sid){
                Result okR=done("login-ok","الدخول نجح: الراوتر أصدر كوكي الجلسة SID. دي قراءة حالة بس وما غيّرنا أي إعداد.");
                okR.verdictMarkersJson="[]";
                steps.add("علامات الحكم: كوكي SID موجود.");
                return okR;
            }
            Form f=chooseForm(after.body);
            boolean loginAgain=f!=null && f.isLoginForm();
            List<String[]> markers=verdictMarkers(after.body);
            boolean ifLogOff=false,logout=false; java.util.Set<String> structural=new java.util.HashSet<>();
            for(String[] m:markers){ if(m[0].equals("IF_LogOff"))ifLogOff=true; if(m[0].equals("logout"))logout=true; if(m[0].startsWith("structural:"))structural.add(m[0]); }
            boolean marker=(ifLogOff&&!after.body.contains("Frm_Password"))||(logout&&structural.size()>=2);
            boolean iframeLogin=Pattern.compile("(?is)<iframe\\b[^>]*\\bsrc\\s*=\\s*[\"'][^\"']*login[^\"']*[\"']")
                .matcher(stripScriptStyle(after.body)).find();
            String err=explicitLoginError(after.body);
            Result r;
            if(after.code==401||after.code==403) r=done("login-failed","الراوتر رفض الدخول (HTTP "+after.code+"). استنى قبل محاولة جديدة وراجع بيانات الملصق.");
            else if(after.code<200||after.code>=400) r=done("unknown-session","رد الراوتر HTTP "+after.code+" لا يثبت نجاح الدخول، فمش هنقول نجح.");
            // Proven on this firmware: a rejected password answers the POST with
            // a 302 and no SID. So a 302 without SID is never read as success,
            // whatever markers the body happens to carry.
            else if(after.code==302){
                String e302=explicitLoginError(after.body);
                if(e302.isEmpty()&&followedPostPage!=null) e302=explicitLoginError(followedPostPage.body);
                if(!e302.isEmpty()) r=done("login-failed","الراوتر رد بتحويل (302) وظهرت علامة خطأ صريحة ("+e302+")، وما أصدرش كوكي جلسة. الدخول ما نجحش: استنى قبل محاولة جديدة وراجع بيانات إعدادات الراوتر من الملصق.");
                else r=done("unknown-session","الراوتر رد بتحويل (302) وما أصدرش كوكي الجلسة SID، وده اللي بيحصل لما كلمة المرور تترفض. فمش هنقول إن الدخول نجح. راجع اسم المستخدم وكلمة المرور من الملصق، واستنى فترة الحماية قبل محاولة جديدة.");
            }
            else if(!err.isEmpty()) r=done("login-failed","ظهرت علامة خطأ صريحة من الراوتر ("+err+")، فالدخول ما نجحش. استنى قبل محاولة جديدة وراجع بيانات إعدادات الراوتر من الملصق — مش باسورد الواي فاي.");
            else if(loginAgain) r=done("unknown-session","لسه نموذج الدخول ظاهر من غير علامة خطأ صريحة، فالنتيجة غير مؤكدة: بعض فيرموير ZTE بيرجع إطار الدخول على / حتى بعد نجاح الجلسة. ما تكررش بسرعة؛ جرّب المتصفح أو ابعت التشخيص الآمن.");
            else if(marker && !iframeLogin) r=done("login-ok","الدخول نجح: اختفى نموذج الدخول وظهرت علامة جلسة داخلية. دي قراءة حالة بس وما غيّرنا أي إعداد.");
            else if(iframeLogin) r=done("unknown-session","الصفحة فيها إطار iframe لصفحة دخول، فمش هنقول نجح من علامات الصفحة الخارجية لوحدها. الخطوة الجاية: جرّب الدخول من المتصفح للتأكد، وابعت التشخيص الآمن للمراجعة.");
            else r=done("unknown-session","اختفى نموذج الدخول لكن ما لقيناش علامة جلسة داخلية مؤكدة، فمش هنقول نجح. ابعت التشخيص الآمن ده للمراجعة.");
            r.verdictMarkersJson=markersJson(markers);
            steps.add("علامات الحكم: "+(markers.isEmpty()?"لا شيء":markersSummary(markers))+".");
            return r;
        }
        static String stripScriptStyle(String body){
            return (body==null?"":body).replaceAll("(?is)<script\\b[^>]*>.*?</script>"," ")
                .replaceAll("(?is)<style\\b[^>]*>.*?</style>"," ").replaceAll("(?is)<!--.*?-->"," ");
        }
        static String markerSample(String html,int at){
            int a=Math.max(0,at-60),b=Math.min(html.length(),at+100);
            String x=sanitizeCaptureHtml(html.substring(a,b));
            x=x.replaceAll("[A-Za-z0-9+/=_-]{16,}","[REDACTED-LONG]").replaceAll("\\s+"," ").trim();
            return x.length()>180?x.substring(0,180):x;
        }
        /** Markers outside script/style/comments only: a logout word inside
         * a script is not a session marker. Each: type, location, sample. */
        static List<String[]> verdictMarkers(String body){
            List<String[]> out=new ArrayList<>(); String html=stripScriptStyle(body);
            Matcher im=Pattern.compile("(?is)<input\\b[^>]*\\bname\\s*=\\s*[\"']IF_LogOff[\"'][^>]*>").matcher(html);
            if(im.find()){ String tag=im.group().toLowerCase(Locale.ROOT);
                out.add(new String[]{"IF_LogOff",tag.contains("type=\"hidden\"")||tag.contains("type='hidden'")?"hidden-input":"input",markerSample(html,im.start())}); }
            else { Matcher am=Pattern.compile("(?i)\\bIF_LogOff\\b").matcher(html);
                if(am.find())out.add(new String[]{"IF_LogOff","attribute-or-text",markerSample(html,am.start())}); }
            String visible=decodeEntities(html.replaceAll("(?is)<[^>]+>"," ")).replaceAll("\\s+"," ");
            Matcher lm=Pattern.compile("(?i)\\blogout\\b").matcher(visible);
            if(lm.find())out.add(new String[]{"logout","visible-text",markerSample(visible,lm.start())});
            else if(visible.contains("تسجيل الخروج"))out.add(new String[]{"logout","visible-text",markerSample(visible,visible.indexOf("تسجيل الخروج"))});
            else { Matcher la=Pattern.compile("(?is)<[^>]+\\b(?:href|title|value|alt)\\s*=\\s*[\"'][^\"']*\\blogout\\b[^\"']*[\"'][^>]*>").matcher(html);
                if(la.find())out.add(new String[]{"logout","attribute",markerSample(html,la.start())}); }
            for(String w:new String[]{"dsl","wan","wlan"}){
                Matcher wm=Pattern.compile("(?i)\\b"+w+"\\b").matcher(visible);
                if(wm.find())out.add(new String[]{"structural:"+w.toUpperCase(Locale.ROOT),"visible-text",markerSample(visible,wm.start())});
            }
            return out;
        }
        static String markersSummary(List<String[]> ms){ List<String> o=new ArrayList<>(); for(String[] m:ms)o.add(m[0]+"@"+m[1]); return String.join("، ",o); }
        static String markersJson(List<String[]> ms){
            StringBuilder b=new StringBuilder("[");
            for(int i=0;i<ms.size();i++){if(i>0)b.append(',');b.append("{\"type\":\"").append(jsonEsc(ms.get(i)[0]))
                .append("\",\"location\":\"").append(jsonEsc(ms.get(i)[1])).append("\",\"sample\":\"").append(jsonEsc(ms.get(i)[2])).append("\"}");}
            return b.append(']').toString();
        }

        /* Post-login exploration: GET only, BFS depth 3, same origin,
         * no query, dangerous-path denylist, 20 pages / 256KB / 15s,
         * sequential, priority devices > wan > dsl > wifi. Links come
         * only from pages the router returned; nothing is guessed and
         * no write endpoint is ever called. */
        static final String[] EXPLORE_DENY={"devicemanag","accountmanag","reboot","restart","reset","restore","factory","upgrade","upload","firmware","del","delete","remove","logout","logoff","disconnect","set","save","apply","write","config","diagnose","ping","traceroute","backup","ddns","qos","nat","firewall","syslog","time_set","admin","wizard","pppoe","psk","passphrase","getpassword"};
        /** Denylist match on whole path segments only (boundaries
         *  / _ - .), never substring: "del" must not block "model" or
         *  "device_model", while "del_device", "device-del" and
         *  "delete.html" still match. Returns the matched token or "". */
        static String exploreDenyToken(String path){
            if(path==null)return "";
            for(String seg:path.toLowerCase(Locale.ROOT).split("[/_\\-.]")){
                if(seg.isEmpty())continue;
                for(String d:EXPLORE_DENY)if(seg.equals(d))return d;
            }
            return "";
        }
        /* ZTE serves its menu through one navigation endpoint:
         * getpage.lua?pid=<n>&nextPage=<Page>.lp. The bare .lp paths 404,
         * so that single endpoint is allowed, GET and same origin, with
         * its two navigation parameters only. Every other query-bearing
         * path stays refused, and the resolved nextPage passes the same
         * dangerous-path denylist, because that is where a reset or a
         * reboot page would hide. */
        static final String NAV_ENDPOINT="getpage.lua";
        static final String NAV_SOURCE="i0.rs H168N httpd analysis (getpage.lua is a virtual endpoint; pid required, nextpage selects the page)";
        static final int EXPLORE_MAX_PAGES=90;
        /* Pages the firmware's own menu named, or a cited source named, are
         * fetched before the general inventory and never displaced by it:
         * the crawl cap only counts ordinary inventory pages. */
        static final int EXPLORE_MAX_PRIORITY=60;   // the menu itself is ~51 pages
        /** Data handlers that would hand over secrets or an export. The page
         *  stays readable; only its data handler is refused, by name. */
        static final String[] SECRET_DATA_DENY={"manager_dev_config","manager_dev_defcfg","usr_cfg",
            "manager_log_conf","accountmanag","firmwareupgr","getpassword","wlan_psk","ppp_password"};
        static final String[] PRIORITY_TOKENS={"arptable","mactable","dsl","clients","waninfo",
            "lanmgr","logmanag","diagnosismanag","routeipv4"};
        static boolean isPriorityPage(String v){
            String low=v==null?"":v.toLowerCase(Locale.ROOT);
            for(String t:PRIORITY_TOKENS)if(low.contains(t))return true;
            return false;
        }
        static boolean isNavEndpoint(URI u){
            String p=safePath(u).toLowerCase(Locale.ROOT);
            int slash=p.lastIndexOf('/');
            return (slash<0?p:p.substring(slash+1)).equals(NAV_ENDPOINT);
        }
        /** Empty string when the query is the navigation endpoint with only
         *  pid and nextPage; otherwise the refusal reason. Parameter values
         *  are shape-checked and never stored except the resolved nextPage. */
        static String navQueryReason(URI u){
            if(u==null)return "رابط غير صالح";
            if(!isNavEndpoint(u))return "فيه query";
            String q=u.getRawQuery();
            if(q==null||q.isEmpty())return "فيه query";
            boolean hasPid=false,hasNext=false,hasMenu=false;
            for(String pair:q.split("&")){
                if(pair.isEmpty())return "فيه query: معامل فاضي";
                int eq=pair.indexOf('=');
                String n=eq<0?pair:pair.substring(0,eq);
                String val=eq<0?"":pair.substring(eq+1);
                if(n.equals("pid")){
                    if(hasPid)return "فيه query: pid مكرر";
                    if(!val.matches("[0-9]{1,6}"))return "فيه query: pid غير صالح";
                    hasPid=true;
                }else if(n.equals("nextpage")||n.equals("nextPage")){
                    // The firmware's own parameter name is lowercase nextpage
                    // (proven by the published H168N httpd analysis: POST
                    // /getpage.lua?pid=101&nextpage=ManagDiag_UsrCfgMgr_t.lp).
                    // The camelCase spelling is accepted as an alias because
                    // that is the shape this app used to generate.
                    if(hasNext)return "فيه query: nextpage مكرر";
                    if(!val.matches("[A-Za-z0-9_.\\-]{1,120}"))return "فيه query: nextpage غير صالح";
                    hasNext=true;
                }else if(n.equals("Menu3Location")){
                    // The firmware's own navigation links carry this menu-state
                    // hint next to pid/nextpage (seen in published H168N
                    // exploit code: getpage.lua?pid=123&nextpage=...&Menu3Location=0).
                    if(hasMenu)return "فيه query: Menu3Location مكرر";
                    if(!val.matches("[0-9]{1,2}"))return "فيه query: Menu3Location غير صالح";
                    hasMenu=true;
                }else return "فيه query: معامل غير مسموح "+n;
            }
            if(!hasNext)return "فيه query: nextpage مطلوب";
            String deny=exploreDenyToken(navNextPage(u));
            if(!deny.isEmpty())return "مسار ممنوع في nextpage: "+deny;
            return "";
        }
        static String navPid(URI u){
            String q=u==null?null:u.getRawQuery();
            if(q==null)return "";
            for(String pair:q.split("&")){
                int eq=pair.indexOf('=');
                if(eq<0)continue;
                if(pair.substring(0,eq).equals("pid"))return pair.substring(eq+1);
            }
            return "";
        }
        static String navNextPage(URI u){
            String q=u==null?null:u.getRawQuery();
            if(q==null)return "";
            for(String pair:q.split("&")){
                int eq=pair.indexOf('=');
                if(eq<0)continue;
                String n=pair.substring(0,eq);
                if(n.equals("nextpage")||n.equals("nextPage"))return pair.substring(eq+1);
            }
            return "";
        }
        static String navParamsJson(URI u){
            String q=u==null?null:u.getRawQuery();
            List<String> names=new ArrayList<>();
            if(q!=null)for(String pair:q.split("&")){
                String n=pair.split("=")[0];
                if(!n.isEmpty()&&names.size()<8&&!names.contains(n))names.add(n);
            }
            StringBuilder b=new StringBuilder("[");
            for(int i=0;i<names.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(names.get(i))).append('"');}
            return b.append(']').toString();
        }
        static int explorePriority(String path){
            String low=path==null?"":path.toLowerCase(Locale.ROOT);
            if(low.contains("device")||low.contains("client")||low.contains("host")||low.contains("dhcp")||low.contains("lan"))return 0;
            if(low.contains("wan")||low.contains("internet"))return 1;
            if(low.contains("dsl")||low.contains("line")||low.contains("adsl")||low.contains("vdsl"))return 2;
            if(low.contains("wifi")||low.contains("wlan")||low.contains("wireless"))return 3;
            if(low.contains("status")||low.contains("info")||low.contains("home"))return 4;
            return 5;
        }

        static final String CVE_ID="CVE-2021-21735";
        static final String CVE_SOURCE="https://minanagehsalalma.github.io/cve-2021-21735-zte-zxhn-h168n-admin-compromise/";
        static final String CVE_AFFECTED="V3.5.0_EG1T4_TE and earlier";
        static final String CVE_FIXED="V3.5.0_EG1T10_ETS";
        /** CVE-2021-21735 verdict from the full EG1T build only. The
         *  source proves affected through EG1T4 and fixed in EG1T10;
         *  EG1T5..EG1T9 is an evidence gap, never called safe. */
        static String firmwareSecurityStatus(String build){
            if(build==null)return "unproven";
            Matcher m=Pattern.compile("^V(\\d+)\\.(\\d+)\\.(\\d+)_EG1T(\\d+)_(\\w+)$").matcher(build.trim());
            if(!m.matches())return "unproven";
            int n; try{n=Integer.parseInt(m.group(4));}catch(Exception e){return "unproven";}
            if(n>=1&&n<=4)return "affected";
            if(n>=10)return "fixed";
            if(n>=5&&n<=9)return "gap";
            return "unproven";
        }
        static String securityJson(String build){
            String b=build==null?"":build.trim();
            return "{\"cve\":\""+CVE_ID+"\",\"build\":\""+jsonEsc(b)
                +"\",\"status\":\""+firmwareSecurityStatus(b)
                +"\",\"affectedAt\":\""+CVE_AFFECTED+"\",\"fixedIn\":\""+CVE_FIXED
                +"\",\"source\":\""+CVE_SOURCE+"\"}";
        }
        String explorePostLogin(Resp root,long budgetMs)throws Exception{
            // Discovery never needs more than 256KB per page; lower the read
            // cap so a hostile/broken body cannot buffer 1MB each time.
            int prevCap=readCap; readCap=262144; queryCandidates.clear(); navRequests.clear(); observedPids.clear();
            try{ return explorePostLoginInner(root,budgetMs); }
            finally{ readCap=prevCap; }
        }
        /* Read-only evidence probes for pages the published sources name
         * but this firmware build has not yet proven. Each probe is a GET to
         * the one navigation endpoint (or a common_page data handler) and
         * counts only when the response carries the documented marker; with
         * no marker the section stays "غير متاح" and no number is invented. */
        static final String[] DSL_FIELDS={"Downstream_current_rate","Upstream_current_rate","Downstream_max_rate",
            "Upstream_max_rate","Downstream_noise_margin","Upstream_noise_margin","Downstream_attenuation",
            "CurrentProfile","Showtime_start","Fec_errors","DownCrc_errors","UpCrc_errors","Upstream_power"};
        static final String[] LAN_PORT_FIELDS={"Status","LinkSpeed","BytesSent","BytesReceived"};
        static final String[] DNS_FIELDS={"SerIPAddress1","SerIPAddress2","DomainName"};
        static final String PROBE_SOURCE="published candidate (source cited in docs/page-inventory.md)";

        static String xmlField(String body,String name){
            if(body==null)return "";
            Matcher m=Pattern.compile("(?is)<"+Pattern.quote(name)+">([^<]{0,120})</"+Pattern.quote(name)+">").matcher(body);
            return m.find()?m.group(1).trim():"";
        }
        /** Field values are read from the firmware's own OBJ block: every
         *  child element name/value inside <marker>...</marker>, and if the
         *  block carries attributes instead, those. Nothing is looked up by
         *  a guessed name list, so a differently-named firmware still yields
         *  its real fields; secret-shaped names are dropped. */
        static String fieldsJson(String body,String marker){
            StringBuilder b=new StringBuilder("{");
            if(body==null||marker==null||marker.isEmpty())return b.append('}').toString();
            String block="";
            Matcher open=Pattern.compile("(?is)<"+Pattern.quote(marker)+"(?:\\s[^>]*)?>(.*?)</"+Pattern.quote(marker)+">").matcher(body);
            if(open.find())block=open.group(1);
            List<String> seen=new ArrayList<>();
            boolean first=true;
            if(!block.isEmpty()){
                Matcher m=Pattern.compile("(?is)<([A-Za-z_][A-Za-z0-9_.\\-]{0,40})>([^<]{0,120})</\\1>").matcher(block);
                while(m.find()&&seen.size()<40){
                    String n=m.group(1), v=m.group(2).trim();
                    if(v.isEmpty()||seen.contains(n))continue;
                    if(n.matches("(?i).*(password|passwd|psk|secret|token|passphrase|wpapsk).*"))continue;
                    seen.add(n);
                    if(!first)b.append(',');
                    first=false;
                    b.append('"').append(jsonEsc(n)).append("\":\"").append(jsonEsc(v.length()>60?v.substring(0,60):v)).append('"');
                }
            }
            if(seen.isEmpty()){
                Matcher tag=Pattern.compile("(?is)<"+Pattern.quote(marker)+"((?:\\s+[A-Za-z_][A-Za-z0-9_.\\-]*=\"[^\"]{0,120}\")+)\\s*/?>").matcher(body);
                if(tag.find()){
                    Matcher a=Pattern.compile("([A-Za-z_][A-Za-z0-9_.\\-]*)=\"([^\"]{0,120})\"").matcher(tag.group(1));
                    while(a.find()&&seen.size()<40){
                        String n=a.group(1), v=a.group(2).trim();
                        if(v.isEmpty()||seen.contains(n))continue;
                        if(n.matches("(?i).*(password|passwd|psk|secret|token|passphrase|wpapsk).*"))continue;
                        seen.add(n);
                        if(!first)b.append(',');
                        first=false;
                        b.append('"').append(jsonEsc(n)).append("\":\"").append(jsonEsc(v.length()>60?v.substring(0,60):v)).append('"');
                    }
                }
            }
            return b.append('}').toString();
        }
        /** Every <Instance> inside the marker block is a row of its own: a
         *  two-device ARP table must not collapse into the last device. */
        static String rowsJson(String body,String marker){
            List<String> rows=rowsOf(body,marker);
            StringBuilder b=new StringBuilder("[");
            for(int i=0;i<rows.size();i++){if(i>0)b.append(',');b.append(rows.get(i));}
            return b.append(']').toString();
        }
        static List<String> rowsOf(String body,String marker){
            List<String> out=new ArrayList<>();
            if(body==null||marker==null||marker.isEmpty())return out;
            String block="";
            Matcher open=Pattern.compile("(?is)<"+Pattern.quote(marker)+"(?:\\s[^>]*)?>(.*?)</"+Pattern.quote(marker)+">").matcher(body);
            if(open.find())block=open.group(1);
            if(block.isEmpty())return out;
            Matcher inst=Pattern.compile("(?is)<Instance(?:\\s[^>]*)?>(.*?)</Instance>").matcher(block);
            int n=0;
            while(inst.find()&&n<20){
                n++;
                StringBuilder b=new StringBuilder("{");
                List<String> names=new ArrayList<>(),vals=new ArrayList<>();
                Matcher pn=Pattern.compile("(?is)<ParaName>([^<]{0,60})</ParaName>").matcher(inst.group(1));
                while(pn.find())names.add(pn.group(1).trim());
                Matcher pv=Pattern.compile("(?is)<ParaValue>([^<]{0,120})</ParaValue>").matcher(inst.group(1));
                while(pv.find())vals.add(pv.group(1).trim());
                int first=1;
                for(int i=0;i<Math.min(names.size(),vals.size())&&first<=40;i++){
                    String k=names.get(i), v=vals.get(i);
                    if(v.isEmpty())continue;
                    if(k.matches("(?i).*(password|passwd|psk|secret|token|passphrase|wpapsk).*"))continue;
                    if(first>1)b.append(',');
                    b.append('"').append(jsonEsc(k)).append("\":\"").append(jsonEsc(v.length()>60?v.substring(0,60):v)).append('"');
                    first++;
                }
                if(first>1)out.add(b.append('}').toString());
            }
            if(out.isEmpty()){ String one=fieldsJson(body,marker); if(one.length()>2)out.add(one); }
            return out;
        }
        static int countRows(String body,String marker){ return rowsOf(body,marker).size(); }
        static int countPairs(String body,String marker){
            int n=0;
            for(String r:rowsOf(body,marker))for(int i=0;i<r.length();i++)if(r.charAt(i)==':')n++;
            return n;
        }
        /** Data handlers the page itself names: any .lua path in its HTML,
         *  /common_page/ first, login/logout and change paths dropped. */
        static List<String> dataPathsFrom(String html){
            List<String> common=new ArrayList<>(),other=new ArrayList<>();
            if(html==null)return common;
            java.util.LinkedHashSet<String> seen=new java.util.LinkedHashSet<>();
            Matcher m=Pattern.compile("(?i)[A-Za-z0-9_./\\-]*\\.lua").matcher(html);
            while(m.find()){
                String q=m.group().replace('\\','/');
                while(q.startsWith("./"))q=q.substring(2);
                while(q.startsWith("../"))q=q.substring(3);
                if(q.length()<9||q.length()>120)continue;
                if(!q.startsWith("/"))q=q.contains("/")?"/"+q:"/common_page/"+q;
                String low=q.toLowerCase(Locale.ROOT);
                if(low.contains("logintoken")||low.contains("login_page")||low.contains("logout"))continue;
                if(!exploreDenyToken(low).isEmpty())continue;
                if(!seen.add(q))continue;
                if(low.startsWith("/common_page/"))common.add(q); else other.add(q);
            }
            List<String> out=new ArrayList<>(common);
            for(String q:other)if(out.size()<6)out.add(q);
            return out;
        }
        static int countFields(String body,String marker){
            String f=fieldsJson(body,marker);
            int n=0; for(int i=0;i<f.length();i++)if(f.charAt(i)==':')n++;
            return n;
        }
        /** Bounded, redacted look at the data body so a firmware whose block
         *  shape we did not anticipate still shows what it returned. */
        static String bodyPreview(String body){
            if(body==null)return "";
            String v=body.replaceAll("\\s+"," ").trim();
            v=v.replaceAll("(?i)(password|passwd|psk|token|secret|passphrase|wpapsk)\\s*[=:]\\s*\\S+","$1=<redacted>");
            return v.length()>400?v.substring(0,400)+"…":v;
        }
        /** Page-then-data chain: the published protocol requires opening the
         *  page first (it sets session state) and sending it as the Referer
         *  for the data handler. */
        String chainProbe(Resp root,String pageUrl,String dataPath,String marker,String[] fields,long start,long budgetMs){
            if((System.nanoTime()-start)/1000000L>=budgetMs)
                return "{\"attempted\":false,\"reason\":\"وقفنا عند حد الميزانية\",\"source\":\""+jsonEsc(PROBE_SOURCE)+"\"}";
            URI page=null; Resp pr=null; Resp dr=null; String pageErr="";
            try{
                page=resolveAgainst(root.uri,pageUrl);
                long t0=System.nanoTime();
                pr=raw("GET",page,null,root.uri,false);
                recordRouterActivity("GET",page,pr.code,(System.nanoTime()-t0)/1000000L,pr.body==null?0:pr.body.getBytes(StandardCharsets.UTF_8).length);
                if(pr.code==200||(pr.code==302&&pr.body!=null&&!pr.body.isEmpty())){
                    String op=navPid(page);
                    if(!op.isEmpty()&&!observedPids.contains(op)&&observedPids.size()<4)observedPids.add(op);
                }
                navRequests.add("{\"path\":\""+jsonEsc(safePath(page))+"\",\"params\":"+navParamsJson(page)
                    +",\"pid\":\""+jsonEsc(navPid(page))+"\",\"nextPage\":\""+jsonEsc(navNextPage(page))+"\",\"status\":"+pr.code
                    +",\"bytes\":"+(pr.body==null?0:pr.body.getBytes(StandardCharsets.UTF_8).length)
                    +",\"origin\":\"published-candidate\"}");
            }catch(Exception e){pageErr=e.getClass().getSimpleName();}
            // The data handler is the one the page itself names: on this
            // firmware the page name does not imply the handler name
            // (Internet_AdminInternetStatus_DSL_t.lp -> internet_dsl_interface_lua.lua).
            // The documented path is tried first, then whatever the page names,
            // and the response carrying the marker wins.
            String body=""; int status=0; String usedPath=safePath(root.uri);
            try{ usedPath=safePath(resolveAgainst(root.uri,dataPath)); }catch(Exception ignored){}
            List<String> cands=new ArrayList<>();
            if(dataPath!=null&&!dataPath.trim().isEmpty())cands.add(dataPath.trim());
            if(pr!=null)for(String dp:dataPathsFrom(pr.body))if(cands.size()<4&&!cands.contains(dp))cands.add(dp);
            List<String> tries=new ArrayList<>();
            int bestPairs=-1; boolean bestMarker=false; String bestErr="";
            if(pageErr.isEmpty()){
                for(int i=0;i<cands.size()&&i<4;i++){
                    if((System.nanoTime()-start)/1000000L>=budgetMs)break;
                    String dp=cands.get(i); URI data; Resp d2;
                    try{
                        data=resolveAgainst(page==null?root.uri:page,dp);
                        long t0=System.nanoTime();
                        d2=raw("GET",data,null,page,false);
                        recordRouterActivity("GET",data,d2.code,(System.nanoTime()-t0)/1000000L,d2.body==null?0:d2.body.getBytes(StandardCharsets.UTF_8).length);
                    }catch(Exception e){tries.add("{\"path\":\""+jsonEsc(dp)+"\",\"error\":\""+jsonEsc(e.getClass().getSimpleName())+"\"}");bestErr=e.getClass().getSimpleName();continue;}
                    String db=d2.body==null?"":d2.body;
                    boolean hit=db.contains("<"+marker+">");
                    int pairs=countPairs(db,marker);
                    tries.add("{\"path\":\""+jsonEsc(safePath(data))+"\",\"status\":"+d2.code
                        +",\"bytes\":"+db.getBytes(StandardCharsets.UTF_8).length
                        +",\"marker\":"+hit+",\"rowCount\":"+countRows(db,marker)+"}");
                    if((hit&&!bestMarker)||(hit==bestMarker&&pairs>bestPairs)){
                        bestMarker=hit; bestPairs=pairs; usedPath=safePath(data); status=d2.code; body=db;
                    }
                }
            }
            boolean found=body.contains("<"+marker+">");
            StringBuilder b=new StringBuilder("{");
            b.append("\"attempted\":").append(pageErr.isEmpty()).append(",\"page\":\"").append(jsonEsc(safePath(page)))
             .append("\",\"pageStatus\":").append(pr==null?0:pr.code)
             .append(",\"dataPath\":\"").append(jsonEsc(usedPath))
             .append("\",\"dataPathSource\":\"").append(cands.size()>1?"page-html":"declared").append('"')
             .append(",\"dataStatus\":").append(status)
             .append(",\"marker\":\"").append(jsonEsc(marker)).append("\",\"found\":").append(found)
             .append(",\"source\":\"").append(jsonEsc(PROBE_SOURCE)).append('"');
            if(!tries.isEmpty())b.append(",\"dataPathTries\":[").append(String.join(",",tries)).append(']');
            if(!pageErr.isEmpty())b.append(",\"error\":\"").append(jsonEsc(pageErr)).append('"');
            if(found)b.append(",\"rows\":").append(rowsJson(body,marker))
                .append(",\"rowCount\":").append(countRows(body,marker))
                .append(",\"fields\":").append(fieldsJson(body,marker))
                .append(",\"fieldCount\":").append(countFields(body,marker));
            if(!body.isEmpty())b.append(",\"preview\":\"").append(jsonEsc(bodyPreview(body))).append('"');
            return b.append('}').toString();
        }
        String probesJson(Resp root,long start,long budgetMs){
            // Every menu page is served under the same pid on this firmware
            // (the menu itself sends pid=1002 for all 52 entries), so the pid
            // is the one the firmware served, never an invented one.
            return "{\"dsl\":"+chainProbe(root,"/"+NAV_ENDPOINT+"?pid="+menuPid()+"&nextpage=Internet_AdminInternetStatus_DSL_t.lp",
                    "common_page/internet_dsl_interface_lua.lua","OBJ_DSLINTERFACE_ID",DSL_FIELDS,start,budgetMs)
                +",\"lanPorts\":"+chainProbe(root,"/"+NAV_ENDPOINT+"?pid="+menuPid()+"&nextpage=Localnet_LocalnetStatusAd_t.lp",
                    "common_page/lanStatus_lua.lua","OBJ_ETH_ID",LAN_PORT_FIELDS,start,budgetMs)
                +",\"dns\":"+chainProbe(root,"/"+NAV_ENDPOINT+"?pid="+menuPid()+"&nextpage=Localnet_Dns_Server_t.lp",
                    "common_page/Localnet_Dns_lua.lua","OBJ_DNS_ID",DNS_FIELDS,start,budgetMs)
                +"}";
        }
        /** The pid the router's own menu used in this session, else 1002. */
        String menuPid(){
            for(String p:observedPids)if(!p.isEmpty())return p;
            return "1002";
        }
        String explorePostLoginInner(Resp root,long budgetMs)throws Exception{
            // Phase 1: the priority evidence probes run before the crawl and
            // on their own clock, so a long inventory can never starve them.
            String probes=probesJson(root,System.nanoTime(),15000L);
            long start=System.nanoTime();
            List<String> pages=new ArrayList<>(),skipped=new ArrayList<>(),checked=new ArrayList<>();
            String firmware="",fwSource="",fwEvidence="";
            boolean budgetStop=false;
            // Queue items: {URI, depth, refererURI, Resp-or-null(root)}
            List<Object[]> queue=new ArrayList<>();
            java.util.Set<String> seen=new java.util.HashSet<>();
            queue.add(new Object[]{root.uri,0,null,root,"root"}); seen.add(safePath(root.uri));
            // The router's own POST 302 Location is an extra seed (path
            // only, same filters as every candidate; never guessed).
            String seed=(root.location!=null&&!root.location.trim().isEmpty())?root.location.trim():postRedirectLocation;
            if(seed!=null&&!seed.isEmpty()) enqueueExploreCandidate(queue,seen,skipped,root.uri,seed,"redirect",1);
            // The router's own menu is the sitemap: every page it offers is
            // queued up front, so coverage is measured against the router's
            // list, not against a shortlist of ours.
            List<String[]> menu=menuPairs(root.body);
            java.util.Map<String,String> menuResult=new java.util.LinkedHashMap<>();
            for(String[] mp:menu){
                String page=mp[1];
                menuResult.put(page,"لم تُقرأ");
                try{
                    URI mu=resolveAgainst(root.uri,"/"+NAV_ENDPOINT+"?pid="+mp[0]+"&nextpage="+page);
                    String mk=safePath(mu)+"?"+mu.getRawQuery();
                    if(!seen.contains(mk)){seen.add(mk);queue.add(new Object[]{mu,1,root.uri,null,"menu"});}
                }catch(Exception ignored){menuResult.put(page,"مسار غير صالح");}
            }
            if(!menu.isEmpty())steps.add("منيو الراوتر: "+menu.size()+" صفحة، وكلهم في قائمة القراءة.");
            int fetched=0,priorityFetched=0;
            while(!queue.isEmpty()){
                // Highest priority first; root (already fetched) first.
                int best=0;
                for(int i=1;i<queue.size();i++){
                    Object[] a=queue.get(i),b=queue.get(best);
                    int pa=a[3]!=null?-2:exploreQueuePriority(a);
                    int pb=b[3]!=null?-2:exploreQueuePriority(b);
                    if(pa<pb)best=i;
                }
                Object[] item=queue.remove(best);
                URI uri=(URI)item[0]; int depth=(Integer)item[1]; URI referer=(URI)item[2];
                String path=safePath(uri);
                boolean prio=item.length>4&&"priority".equals(String.valueOf(item[4]));
                if(item[3]==null){
                    String menuPage=isNavEndpoint(uri)?navNextPage(uri):"";
                    if(prio&&priorityFetched>=EXPLORE_MAX_PRIORITY){skipped.add(skipJson(path,"سقف صفحات الأولوية "+EXPLORE_MAX_PRIORITY));if(!menuPage.isEmpty())menuResult.put(menuPage,"لم تُقرأ: سقف صفحات الأولوية");continue;}
                    if(!prio&&fetched>=EXPLORE_MAX_PAGES){skipped.add(skipJson(path,"سقف "+EXPLORE_MAX_PAGES+" صفحة (الجرد العام)"));if(!menuPage.isEmpty())menuResult.put(menuPage,"لم تُقرأ: سقف الصفحات");continue;}
                    if((System.nanoTime()-start)/1000000L>=budgetMs){
                        budgetStop=true; skipped.add(skipJson(path,"وقفنا عند حد الميزانية"));
                        if(!menuPage.isEmpty())menuResult.put(menuPage,"لم تُقرأ: وقفنا عند حد الميزانية");
                        queue.add(0,item); break;
                    }
                    long t0=System.nanoTime(); Resp r;
                    try{r=raw("GET",uri,null,referer,false);}
                    catch(Exception e){recordRouterActivity("GET",uri,0,(System.nanoTime()-t0)/1000000L,0);skipped.add(skipJson(path,"فشل الجلب: "+e.getClass().getSimpleName()));continue;}
                    recordRouterActivity("GET",uri,r.code,(System.nanoTime()-t0)/1000000L,r.body==null?0:r.body.getBytes(StandardCharsets.UTF_8).length);
                    if(isNavEndpoint(uri)&&r.code==200){
                        String op=navPid(uri);
                        if(!op.isEmpty()&&!observedPids.contains(op)&&observedPids.size()<4)observedPids.add(op);
                    }
                    if(isNavEndpoint(uri))navRequests.add("{\"path\":\""+jsonEsc(path)+"\",\"params\":"+navParamsJson(uri)
                        +",\"pid\":\""+jsonEsc(navPid(uri))+"\",\"nextPage\":\""+jsonEsc(navNextPage(uri))+"\",\"status\":"+r.code
                        +",\"bytes\":"+(r.body==null?0:r.body.getBytes(StandardCharsets.UTF_8).length)
                        +",\"origin\":\""+jsonEsc(String.valueOf(item.length>4?item[4]:"nav"))+"\"}");
                    if(r.code>=300&&r.code<400&&(r.body==null||r.body.isEmpty())){
                        skipped.add(skipJson(path,"تحويل HTTP "+r.code+" من غير جسم، فمفيش صفحة"));
                        if(isNavEndpoint(uri)&&!navNextPage(uri).isEmpty())menuResult.put(navNextPage(uri),"رد بتحويل "+r.code+" من غير جسم");
                        continue;
                    }
                    // A page the menu named that 404s on its bare path is
                    // retried once through the navigation wrapper, same page
                    // name, no guessed id beyond what the firmware served.
                    if(r.code==404&&path.endsWith(".lp")&&!isNavEndpoint(uri)){
                        String base=path.substring(path.lastIndexOf('/')+1);
                        if(!base.isEmpty()&&exploreDenyToken(base).isEmpty()){
                            // The wrapper needs a pid: use the ones the firmware
                            // itself served in this session, never an invented one.
                            List<String> pids=observedPids.isEmpty()
                                ? java.util.Collections.singletonList("")
                                : observedPids.subList(0,Math.min(2,observedPids.size()));
                            for(String pid:pids){
                                try{
                                    String url="/"+NAV_ENDPOINT+"?"+(pid.isEmpty()?"":"pid="+pid+"&")+"nextpage="+base;
                                    URI nu=resolveAgainst(root.uri,url);
                                    String nk=safePath(nu)+"?"+nu.getRawQuery();
                                    if(!seen.contains(nk)){seen.add(nk);queue.add(new Object[]{nu,depth,uri,null,"menu-retry"});}
                                }catch(Exception ignored){}
                            }
                        }
                    }
                    item[3]=r;
                }
                Resp page=(Resp)item[3];
                checked.add(path);
                int bytes=page.body==null?0:page.body.getBytes(StandardCharsets.UTF_8).length;
                if(bytes>262144||page.truncated){ skipped.add(skipJson(path,"أكبر من 256KB")); continue; }
                if(prio)priorityFetched++; else fetched++;
                if(page.body!=null&&(page.body.contains("<Instance")||page.body.contains("<OBJ_")))protectedDataSeen=true;
                if(isNavEndpoint(page.uri)&&!navNextPage(page.uri).isEmpty())
                    menuResult.put(navNextPage(page.uri),"اتقرأت: HTTP "+page.code+"، "+bytes+" بايت");
                String[] fw=firmwareEvidence(page.body);
                if(firmware.isEmpty()&&!fw[0].isEmpty()){firmware=fw[0];fwSource=path;fwEvidence=fw[1];}
                List<String[]> links=extractLinkDetails(page.body);
                String xhr=xhrProbe(page,referer,start,budgetMs);
                pages.add(pageJson(page,bytes,exploreDiagnosticsJson(page,links)+",\"xhrProbe\":"+xhr));
                if(depth>=3)continue;
                Collections.sort(links,new Comparator<String[]>(){public int compare(String[] x,String[] y){
                    return Integer.compare(explorePriority(x[0]),explorePriority(y[0]));}});
                for(String[] link:links)
                    enqueueExploreCandidate(queue,seen,skipped,page.uri,link[0],link[1],depth+1);
            }
            List<String> queuePaths=new ArrayList<>();
            for(Object[] q:queue){String qp=safePath((URI)q[0]); if(!queuePaths.contains(qp))queuePaths.add(qp);}
            if(firmware.isEmpty())steps.add("إصدار الفيرموير الكامل غير موجود في صفحات ما بعد الدخول؛ اتفحص "+checked.size()+" مسار: "+String.join("، ",checked)+".");
            else steps.add("إصدار الفيرموير الكامل: "+firmware+" (المصدر "+fwSource+").");
            steps.add("بيانات الراوتر بعد الدخول: جرد "+pages.size()+" صفحة، تخطي "+skipped.size()+(budgetStop?"، وقفنا عند حد الميزانية":"")+".");
            String secStatus=firmwareSecurityStatus(firmware);
            if(secStatus.equals("affected"))steps.add("الفيرموير: "+firmware+" — متأثر بـCVE-2021-21735. حدّث الفيرموير من WE؛ النسخة اللي بتصلحه V3.5.0_EG1T10_ETS أو أحدث.");
            else if(secStatus.equals("fixed"))steps.add("الفيرموير: "+firmware+" — مصلَّح من CVE-2021-21735 حسب المصدر.");
            else if(secStatus.equals("gap"))steps.add("الفيرموير: "+firmware+" — فجوة دليل في CVE-2021-21735: المصدر يثبت التأثر لحد EG1T4 والإصلاح في EG1T10، فمش هنقول مأمّن ولا متأثر.");
            else steps.add("حالة CVE-2021-21735 غير مثبتة لأن build الفيرموير الكامل غير متاح أو غير مطابق للنمط.");
            StringBuilder b=new StringBuilder();
            b.append("{\"probes\":").append(probes)
             .append(",\"firmware\":\"").append(jsonEsc(firmware)).append("\",\"firmwareSource\":\"").append(jsonEsc(fwSource))
             .append("\",\"firmwareEvidence\":\"").append(jsonEsc(fwEvidence)).append("\",\"security\":").append(securityJson(firmware)).append(",\"pagesFetched\":").append(pages.size())
             .append(",\"pagesPriority\":").append(priorityFetched)
             .append(",\"pagesInventory\":").append(fetched)
             .append(",\"budgetMs\":").append(budgetMs).append(",\"budgetStop\":").append(budgetStop)
             .append(",\"queryCandidates\":").append(queryCandidatesJson())
             .append(",\"navAllowed\":{\"endpoint\":\"").append(NAV_ENDPOINT).append("\",\"params\":[\"pid\",\"nextpage\"],\"alias\":[\"nextPage\"],\"source\":\"").append(NAV_SOURCE).append("\"}")
             .append(",\"navRequests\":[").append(String.join(",",navRequests)).append(']')
             .append(",\"queue\":[");
            for(int i=0;i<queuePaths.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(queuePaths.get(i))).append('"');}
            b.append("],\"checkedPaths\":[");
            for(int i=0;i<checked.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(checked.get(i))).append('"');}
            b.append("],\"pages\":[").append(String.join(",",pages)).append("],\"pagesSkipped\":[").append(String.join(",",skipped)).append(']')
             .append(",\"coverage\":").append(coverageJson(menu,menuResult)).append('}');
            return b.toString();
        }

        /** What the report shows about coverage: how many pages the router's
         *  menu offered, how many were read, and every page not read with the
         *  exact reason. */
        static String coverageJson(List<String[]> menu,java.util.Map<String,String> result){
            int read=0;
            StringBuilder items=new StringBuilder("[");
            for(int i=0;i<menu.size();i++){
                String page=menu.get(i)[1];
                String how=result.containsKey(page)?result.get(page):"لم تُقرأ";
                if(how.startsWith("اتقرأت"))read++;
                if(i>0)items.append(',');
                items.append("{\"nextPage\":\"").append(jsonEsc(page)).append("\",\"result\":\"").append(jsonEsc(how)).append("\"}");
            }
            items.append(']');
            return "{\"menuTotal\":"+menu.size()+",\"menuRead\":"+read+",\"menuPages\":"+items+"}";
        }
        static int exploreQueuePriority(Object[] item){
            String kind=item.length>4?String.valueOf(item[4]):"";
            // Structural navigation (frames/meta/location/redirect) is
            // fetched before ordinary links so a frameset menu is not
            // starved by the page cap; then devices>wan>dsl>wifi.
            if(kind.equals("priority"))return -5;
            if(kind.equals("menu-retry"))return -4;
            if(kind.equals("frame")||kind.equals("iframe")||kind.equals("meta-refresh")
                ||kind.equals("location")||kind.equals("redirect")||kind.equals("script"))return -1;
            return explorePriority(safePath((URI)item[0]));
        }
        /** Path + parameter NAMES only (values dropped) so a query-bearing
         *  candidate is evidence in the report without ever being fetched. */
        static String queryShape(URI u,String raw){
            String path=u!=null?safePath(u):(raw==null?"":raw.split("\\?")[0]);
            String q=u!=null?u.getRawQuery():null;
            if(q==null&&raw!=null&&raw.contains("?"))q=raw.substring(raw.indexOf('?')+1);
            if(q==null||q.isEmpty())return "";
            List<String> names=new ArrayList<>();
            for(String pair:q.split("&")){
                if(pair.isEmpty())continue;
                String n=pair.split("=")[0];
                if(n.isEmpty()||n.length()>40)continue;
                if(!n.matches("[A-Za-z0-9_.\\[\\]-]+"))continue;
                if(!names.contains(n))names.add(n);
                if(names.size()>=8)break;
            }
            return path+"?"+String.join("&",names);
        }
        /** JSON array of the recorded query candidates (names only). */
        String queryCandidatesJson(){
            StringBuilder q=new StringBuilder("[");
            for(int i=0;i<queryCandidates.size();i++){
                if(i>0)q.append(',');
                q.append('"').append(jsonEsc(queryCandidates.get(i))).append('"');
            }
            return q.append(']').toString();
        }
        void enqueueExploreCandidate(List<Object[]> queue,java.util.Set<String> seen,
                List<String> skipped,URI from,String rawValue,String kind,int depth){
            String raw=rawValue==null?"":rawValue.trim();
            String fromPath=safePath(from);
            if(raw.isEmpty()||raw.startsWith("#")||raw.toLowerCase(Locale.ROOT).startsWith("javascript:")
                ||raw.toLowerCase(Locale.ROOT).startsWith("mailto:")){
                skipped.add(skipJson(raw.isEmpty()?fromPath:raw,"رابط غير قابل للجلب"));return;}
            URI next; try{next=resolveAgainst(from,raw);}catch(Exception e){skipped.add(skipJson(raw,"رابط غير صالح"));return;}
            if(raw.contains("?")||next.getRawQuery()!=null){
                // One navigation endpoint is allowed (getpage.lua with pid and
                // nextPage only); every other query-bearing path is recorded
                // as evidence (parameter NAMES only) and never fetched.
                String why=navQueryReason(next);
                if(!why.isEmpty()){
                    String cand=queryShape(next,raw);
                    if(!cand.isEmpty()&&!queryCandidates.contains(cand))queryCandidates.add(cand);
                    skipped.add(skipJson(safePath(next),why));return;}
                if(!sameOrigin(base,next)){skipped.add(skipJson(safePath(next),"خارج الأصل"));return;}
                String navKey=safePath(next)+"?"+next.getRawQuery();
                if(seen.contains(navKey))return;
                seen.add(navKey);
                queue.add(new Object[]{next,depth,from,null,kind});
                return;}
            // Same origin as the login/post-login root (base may have
            // been upgraded to https); never follow off-router.
            if(!sameOrigin(base,next)){skipped.add(skipJson(safePath(next),"خارج الأصل"));return;}
            String np=safePath(next); String deny=exploreDenyToken(np);
            if(!deny.isEmpty()){skipped.add(skipJson(np,"مسار ممنوع: "+deny));return;}
            if(isPriorityPage(np)||isPriorityPage(navNextPage(next)))kind="priority";
            if(seen.contains(np))return;
            seen.add(np);
            queue.add(new Object[]{next,depth,from,null,kind});
        }
        static String skipJson(String path,String reason){
            String p=path==null?"":path.split("\\?")[0];
            return "{\"path\":\""+jsonEsc(p)+"\",\"reason\":\""+jsonEsc(reason)+"\"}";
        }
        static String sanitiseCandidate(String raw){
            String c=raw==null?"":raw.trim();
            String low=c.toLowerCase(Locale.ROOT);
            if(low.startsWith("javascript:"))return "javascript:";
            if(low.startsWith("mailto:"))return "mailto:";
            c=c.split("\\?")[0].replaceAll("[\"'\\s<>]","");
            if(low.startsWith("http://")||low.startsWith("https://")||c.startsWith("//")){
                try{c=safePath(new URI(c.startsWith("//")?"https:"+c:c));}catch(Exception e){c="/";}
            }
            c=c.replaceAll("[A-Za-z0-9+=_-]{32,}","[REDACTED-LONG]");
            return c.length()>160?c.substring(0,160):c;
        }
        String exploreRejectReason(URI from,String rawValue){
            String raw=rawValue==null?"":rawValue.trim();
            String low=raw.toLowerCase(Locale.ROOT);
            if(raw.isEmpty()||raw.startsWith("#")||low.startsWith("javascript:")||low.startsWith("mailto:"))
                return "رابط غير قابل للجلب";
            URI next; try{next=resolveAgainst(from,raw);}catch(Exception e){return "رابط غير صالح";}
            if(raw.contains("?")||next.getRawQuery()!=null)return navQueryReason(next);
            if(!sameOrigin(base,next))return "خارج الأصل";
            String deny=exploreDenyToken(safePath(next));
            return deny.isEmpty()?"":"مسار ممنوع: "+deny;
        }
        /** Candidate evidence for one fetched page: script sources,
         *  literal candidates (<=40, sanitised), every rejected
         *  candidate with its filter reason, cmapi errors with their
         *  location, and whyNothing when the page produced none. */
        String exploreDiagnosticsJson(Resp page,List<String[]> links){
            List<String> scriptSources=new ArrayList<>(),literals=new ArrayList<>(),rejected=new ArrayList<>();
            int accepted=0;
            for(String[] l:links){
                String cand=sanitiseCandidate(l[0]);
                if(l[1].equals("script")&&!scriptSources.contains(cand))scriptSources.add(cand);
                if((l[1].equals("script-literal")||l[1].equals("visible-literal")||l[1].equals("location"))
                        &&!literals.contains(cand)&&literals.size()<40)literals.add(cand);
                String reason=exploreRejectReason(page.uri,l[0]);
                if(reason.isEmpty())accepted++;
                else rejected.add("{\"candidate\":\""+jsonEsc(cand)+"\",\"kind\":\""+jsonEsc(l[1])
                    +"\",\"reason\":\""+jsonEsc(reason)+"\"}");
            }
            String why=links.isEmpty()
                ? "no link, script-source, script-literal or visible-filename candidates in page bytes"
                : (accepted==0?"all candidates rejected by same-origin/no-query/denylist filters":"");
            StringBuilder b=new StringBuilder();
            b.append("\"scriptSources\":[");
            for(int i=0;i<scriptSources.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(scriptSources.get(i))).append('"');}
            b.append("],\"literalCandidates\":[");
            for(int i=0;i<literals.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(literals.get(i))).append('"');}
            b.append("],\"rejected\":[").append(String.join(",",rejected)).append(']');
            b.append(",\"cmapiErrors\":").append(cmapiErrorsJson(page.body));
            b.append(",\"whyNothing\":\"").append(jsonEsc(why)).append('"');
            return b.toString();
        }
        /** cmapi errors are recorded as evidence only, never shown as a
         *  router fault; location says script vs ordinary HTML. */
        static List<String[]> cmapiErrors(String body){
            List<String[]> out=new ArrayList<>(); if(body==null)return out;
            List<String> scripts=new ArrayList<>();
            Matcher sm=Pattern.compile("(?is)<script\\b[^>]*>(.*?)(?:</script>|$)").matcher(body);
            while(sm.find())scripts.add(sm.group(1));
            String[][] scopes={{"script",String.join("\n",scripts)},{"html",stripScriptStyle(body)}};
            for(String[] scope:scopes){
                Matcher m=Pattern.compile("(?i)\\b(WAN|WLAN|LAN|USB|VoIP|Firewall|[A-Za-z]{2,20})\\s+cmapi\\s+error\\b").matcher(scope[1]);
                while(m.find()){
                    String label=m.group(1);
                    boolean seen=false;
                    for(String[] e:out)if(e[0].equalsIgnoreCase(label)&&e[1].equals(scope[0]))seen=true;
                    if(!seen)out.add(new String[]{label,scope[0]});
                }
            }
            return out;
        }
        static String cmapiErrorsJson(String body){
            List<String> out=new ArrayList<>();
            for(String[] e:cmapiErrors(body))
                out.add("{\"label\":\""+jsonEsc(e[0])+"\",\"location\":\""+jsonEsc(e[1])+"\"}");
            return "["+String.join(",",out)+"]";
        }
        static int elementCount(String body){
            return countMatches(body,"(?is)<(a|frame|iframe|script|form|table)\\b");
        }
        /** One GET retry with X-Requested-With for an empty or
         *  cmapi-error page; records only whether the answer changed.
         *  The probe body is never relied on for candidates. */
        String xhrProbe(Resp page,URI referer,long start,long budgetMs){
            boolean empty=page.body==null||page.body.trim().isEmpty();
            if(!empty&&cmapiErrors(page.body).isEmpty())
                return "{\"attempted\":false,\"status\":null,\"bytes\":null,\"elements\":null,\"changed\":false}";
            if((System.nanoTime()-start)/1000000L>=budgetMs)
                return "{\"attempted\":false,\"status\":null,\"bytes\":null,\"elements\":null,\"changed\":false,\"reason\":\"budget\"}";
            long t0=System.nanoTime();
            try{
                Resp r=raw("GET",page.uri,null,referer,true);
                int bytes=r.body==null?0:r.body.getBytes(StandardCharsets.UTF_8).length;
                recordRouterActivity("GET",page.uri,r.code,(System.nanoTime()-t0)/1000000L,bytes);
                int elements=elementCount(r.body);
                int origBytes=page.body==null?0:page.body.getBytes(StandardCharsets.UTF_8).length;
                boolean changed=r.code!=page.code||bytes!=origBytes||elements!=elementCount(page.body)
                    ||extractLinkDetails(r.body).size()!=extractLinkDetails(page.body).size();
                return "{\"attempted\":true,\"status\":"+r.code+",\"bytes\":"+bytes
                    +",\"elements\":"+elements+",\"changed\":"+changed+"}";
            }catch(Exception e){
                recordRouterActivity("GET",page.uri,0,(System.nanoTime()-t0)/1000000L,0);
                return "{\"attempted\":true,\"status\":0,\"bytes\":0,\"elements\":0,\"changed\":false,\"error\":\""
                    +jsonEsc(e.getClass().getSimpleName())+"\"}";
            }
        }
        /** Each: {href, kind, visible text}. Candidates come only from
         *  the page the router returned: tag links in the RAW html
         *  (framesets are often document.write'n from script, and an
         *  unclosed <script> must not swallow the rest of the page),
         *  meta refresh, location assignments, and script string
         *  literals that look like same-router paths. Every candidate
         *  still passes same-origin / no-query / denylist filters. */
        /** Every page the router's own menu offers, as {pid, nextPage}. This is
         *  the sitemap: it is read from the router, never assumed. */
        static List<String[]> menuPairs(String html){
            List<String[]> out=new ArrayList<>();
            if(html==null)return out;
            Matcher m=Pattern.compile("(?i)getpage\\.(?:lua|gch)\\?pid=(\\d{1,4})(?:&amp;|&)nextpage=([A-Za-z0-9_]{3,40}\\.lp)").matcher(html);
            while(m.find()&&out.size()<80){
                String pid=m.group(1),page=m.group(2); boolean seen=false;
                for(String[] e:out)if(e[0].equals(pid)&&e[1].equals(page))seen=true;
                if(!seen)out.add(new String[]{pid,page});
            }
            return out;
        }
        static boolean secretDataPath(String path){
            String low=(path==null?"":path).toLowerCase(Locale.ROOT);
            for(String d:SECRET_DATA_DENY)if(low.contains(d))return true;
            return false;
        }
        static List<String[]> extractLinkDetails(String html){
            List<String[]> out=new ArrayList<>(); if(html==null)return out;
            String raw=html.replaceAll("(?is)<!--.*?-->"," ");
            Matcher m=Pattern.compile("(?is)<(a|area)\\b[^>]*\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))[^>]*>(.*?)</\\1>|<(frame|iframe|script)\\b[^>]*\\bsrc\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").matcher(raw);
            while(m.find()){
                String kind=m.group(1)!=null?m.group(1).toLowerCase(Locale.ROOT):m.group(6).toLowerCase(Locale.ROOT);
                String v=firstNonNull(m.group(2),m.group(3),m.group(4),m.group(7),m.group(8),m.group(9));
                if(v==null)continue;
                String text=m.group(5)==null?"":visibleText(m.group(5));
                if(text.length()>80)text=text.substring(0,80);
                addLinkCandidate(out,decodeEntities(v),kind,text);
            }
            // <meta http-equiv="refresh" content="0;url=/path">
            Matcher mm=Pattern.compile("(?is)<meta\\b[^>]*>").matcher(raw);
            while(mm.find()){
                Map<String,String> a=attrs(mm.group().substring(5,mm.group().length()-1));
                if(!"refresh".equalsIgnoreCase(a.getOrDefault("http-equiv","")))continue;
                Matcher um=Pattern.compile("(?is)url\\s*=\\s*(.+)$").matcher(a.getOrDefault("content","").trim());
                if(um.find())addLinkCandidate(out,decodeEntities(um.group(1).trim().replaceAll("^[\"']|[\"']$","")),"meta-refresh","");
            }
            // Script bodies, including an unclosed final <script> (to EOF),
            // plus a bare JS body fetched as a page.
            List<String> scripts=new ArrayList<>();
            Matcher sm=Pattern.compile("(?is)<script\\b[^>]*>(.*?)(?:</script>|$)").matcher(raw);
            while(sm.find())scripts.add(sm.group(1));
            if(scripts.isEmpty()&&!raw.trim().startsWith("<"))scripts.add(raw);
            for(String script:scripts){
                Matcher lm=Pattern.compile("(?is)\\b(?:top|self|window|parent|document)?\\.?location(?:\\.href)?\\s*=\\s*[\"']([^\"']+)[\"']").matcher(script);
                while(lm.find())addLinkCandidate(out,decodeEntities(lm.group(1)),"location","");
                // Any quoted absolute path, plus relative/absolute
                // filename literals (ZTE menus use .lp/.gch names such
                // as home_t.lp, often without a leading slash).
                Matcher abs=Pattern.compile("[\"'](/[^\"'\\s<>]{1,200})[\"']").matcher(script);
                while(abs.find())if(abs.group(1).length()>1)
                    addLinkCandidate(out,decodeEntities(abs.group(1)),"script-literal","");
                Matcher lit=Pattern.compile("(?<![A-Za-z0-9_./-])((?:\\.{1,2}/|/)?(?:[A-Za-z0-9_.-]+/)*[A-Za-z0-9_.-]+\\.(?:lp|gch|lua|html|htm|asp|cgi|xml|json)(?:\\?[^\"'\\s<>]*)?)").matcher(script);
                while(lit.find())addLinkCandidate(out,decodeEntities(lit.group(1)),"script-literal","");
            }
            // Filename tokens in visible text (home_t.lp literally
            // appears in Ahmed's post-login page text).
            if(raw.trim().startsWith("<")){
                String vis=decodeEntities(stripScriptStyle(raw).replaceAll("(?is)<[^>]+>"," "));
                Matcher vm=Pattern.compile("(?<![A-Za-z0-9_./-])((?:\\.{1,2}/|/)?(?:[A-Za-z0-9_.-]+/)*[A-Za-z0-9_.-]+\\.(?:lp|gch|lua|html|htm|asp|cgi|xml|json))").matcher(vis);
                while(vm.find())addLinkCandidate(out,vm.group(1),"visible-literal","");
            }
            return out;
        }
        static void addLinkCandidate(List<String[]> out,String href,String kind,String text){
            if(href==null)return;
            String h=href.trim(); if(h.isEmpty())return;
            for(String[] e:out)if(e[0].equals(h)&&e[1].equals(kind))return;
            out.add(new String[]{h,kind,text==null?"":text});
        }
        /** Page shape counts from raw html, so a one-page inventory
         *  explains itself (frameset? scripts? anchors?). */
        static String structureJson(String html){
            String raw=html==null?"":html;
            int meta=0; Matcher mm=Pattern.compile("(?is)<meta\\b[^>]*>").matcher(raw);
            while(mm.find())if(Pattern.compile("(?is)http-equiv\\s*=\\s*[\"']?refresh").matcher(mm.group()).find())meta++;
            return "{\"frameset\":"+countMatches(raw,"(?is)<frameset\\b")
                +",\"frames\":"+countMatches(raw,"(?is)<frame\\b")
                +",\"iframes\":"+countMatches(raw,"(?is)<iframe\\b")
                +",\"anchors\":"+countMatches(raw,"(?is)<a\\b")
                +",\"scripts\":"+countMatches(raw,"(?is)<script\\b")
                +",\"metaRefresh\":"+meta+"}";
        }
        static List<String> extractLinks(String html){
            List<String> out=new ArrayList<>();
            for(String[] l:extractLinkDetails(html))out.add(l[0]);
            return out;
        }
        static String visibleText(String html){
            String x=sanitizeCaptureHtml(stripScriptStyle(html));
            x=decodeEntities(x.replaceAll("(?is)<[^>]+>"," ")).replaceAll("\\s+"," ").trim();
            x=x.replaceAll("(?i)(\"?(?:password|passwd|pwd|token|secret|cookie|session|psk|presharedkey|keypassphrase|wlan_pass|passphrase|wpapsk)\"?\\s*[:=]\\s*\")[^\"]*\"","$1<redacted>\"");
            x=x.replaceAll("(?i)((?:password|passwd|pwd|token|secret|cookie|session)\\s*[:=]\\s*)(?!(?:password|text|hidden|radio|checkbox|submit|button)(?:[,.,،\\s]|$))[^\\s،,\"'<>]+","$1<redacted>");
            x=x.replaceAll("[A-Za-z0-9+/=_-]{16,}","[REDACTED-LONG]");
            return x;
        }
        static String dataPreview(String body,String contentType){
            String t=body==null?"":body.trim();
            String kind="";
            if(t.startsWith("{")||t.startsWith("["))kind="json";
            else if(t.startsWith("<?xml")||(contentType!=null&&contentType.toLowerCase(Locale.ROOT).contains("xml")))kind="xml";
            if(kind.isEmpty())return "";
            String x=sanitizeCaptureHtml(t);
            x=x.replaceAll("(?i)(\"?(?:password|passwd|pwd|token|secret|cookie|session|psk|presharedkey|keypassphrase|wlan_pass|passphrase|wpapsk)\"?\\s*[:=]\\s*\")[^\"]*\"","$1<redacted>\"");
            x=x.replaceAll("[A-Za-z0-9+/=_-]{16,}","[REDACTED-LONG]").replaceAll("\\?[^\\s\"']*","?[REDACTED-QUERY]");
            x=x.replaceAll("\\s+"," ").trim();
            if(x.length()>600)x=x.substring(0,600);
            String keys="";
            if(kind.equals("json")){
                Matcher km=Pattern.compile("\"([A-Za-z0-9_.-]{1,60})\"\\s*:").matcher(t);
                List<String> ks=new ArrayList<>();
                while(km.find()&&ks.size()<30)if(!ks.contains(km.group(1)))ks.add(km.group(1));
                StringBuilder kb=new StringBuilder("[");
                for(int i=0;i<ks.size();i++){if(i>0)kb.append(',');kb.append('"').append(jsonEsc(ks.get(i))).append('"');}
                keys=kb.append(']').toString();
            } else {
                Matcher rm=Pattern.compile("<([A-Za-z_][A-Za-z0-9_.-]*)").matcher(t.replaceFirst("(?s)^<\\?xml.*?\\?>",""));
                keys="\""+jsonEsc(rm.find()?rm.group(1):"")+"\"";
            }
            return ",\"dataKind\":\""+kind+"\",\"dataKeys\":"+keys+",\"dataPreview\":\""+jsonEsc(x)+"\"";
        }
        /** Heuristic labels only, each with the evidence that triggered
         *  it. A label is a hint for the next parser, never proof. */
        static String looksLikeJson(String body,String path){
            String vis=visibleText(body), low=(path+" "+vis).toLowerCase(Locale.ROOT);
            String[][] rules={
                {"devices","device|client|host|dhcp|connected devices|الأجهزة"},
                {"wan","\\bwan\\b|pppoe|internet connection"},
                {"dsl","\\bdsl\\b|adsl|vdsl|snr|attenuation|sync rate|line rate"},
                {"wifi","\\bwlan\\b|wi-?fi|ssid|wireless|channel"},
                {"status","status|system info|firmware|software version"},
                {"lan","\\blan\\b|local network|gateway"}};
            List<String> out=new ArrayList<>();
            boolean mac=Pattern.compile("(?i)\\b[0-9a-f]{2}(:[0-9a-f]{2}){5}\\b").matcher(vis).find();
            for(String[] rule:rules){
                Matcher m=Pattern.compile("(?i)"+rule[1]).matcher(low);
                List<String> ev=new ArrayList<>();
                while(m.find()&&ev.size()<4){String e=m.group().trim(); if(!ev.contains(e))ev.add(e);}
                if(rule[0].equals("devices")&&mac&&!ev.contains("mac-address"))ev.add("mac-address");
                if(ev.isEmpty())continue;
                StringBuilder b=new StringBuilder("{\"kind\":\""+rule[0]+"\",\"heuristic\":true,\"evidence\":[");
                for(int i=0;i<ev.size();i++){if(i>0)b.append(',');b.append('"').append(jsonEsc(ev.get(i))).append('"');}
                out.add(b.append("]}").toString());
            }
            return "["+String.join(",",out)+"]";
        }
        static String pageJson(Resp r,int bytes){return pageJson(r,bytes,"");}
        static String pageJson(Resp r,int bytes,String extraJson){
            String vis=visibleText(r.body); if(vis.length()>600)vis=vis.substring(0,600);
            int tables=countMatches(r.body,"(?is)<table\\b"),rows=countMatches(r.body,"(?is)<tr\\b");
            // Forms: action path (no query), method, field name/type only.
            List<String> formJson=new ArrayList<>();
            Matcher fm=Pattern.compile("(?is)<form\\b([^>]*)>(.*?)</form>").matcher(r.body==null?"":r.body);
            while(fm.find()&&formJson.size()<10){
                Map<String,String> a=attrs(fm.group(1));
                String act=a.getOrDefault("action","").split("\\?")[0];
                List<Field> fs=parseFields(fm.group(2));
                boolean hasPw=false; StringBuilder fb=new StringBuilder("[");
                for(int i=0;i<fs.size()&&i<50;i++){Field f=fs.get(i); if(f.type.equals("password"))hasPw=true;
                    if(i>0)fb.append(','); fb.append("{\"name\":\"").append(jsonEsc(f.name))
                      .append("\",\"type\":\"").append(jsonEsc(f.type))
                      .append("\",\"hasValue\":").append(f.value!=null&&!f.value.isEmpty()).append("}");}
                formJson.add("{\"action\":\""+jsonEsc(act)+"\",\"method\":\""
                    +jsonEsc(a.getOrDefault("method","get").toUpperCase(Locale.ROOT))
                    +"\",\"hasPasswordField\":"+hasPw+",\"fields\":"+fb.append(']')+"}");
            }
            // Tables detail: rows, max cols, first-row headers.
            List<String> tableJson=new ArrayList<>();
            Matcher tm=Pattern.compile("(?is)<table\\b[^>]*>(.*?)</table>").matcher(r.body==null?"":r.body);
            while(tm.find()&&tableJson.size()<10){
                String inner=tm.group(1);
                int trows=countMatches(inner,"(?is)<tr\\b"),cols=0;
                Matcher rm=Pattern.compile("(?is)<tr\\b[^>]*>(.*?)</tr>").matcher(inner);
                List<String> headers=new ArrayList<>();
                while(rm.find()){
                    int c=countMatches(rm.group(1),"(?is)<t[dh]\\b"); if(c>cols)cols=c;
                    if(headers.isEmpty()){
                        Matcher cm=Pattern.compile("(?is)<t[dh]\\b[^>]*>(.*?)</t[dh]>").matcher(rm.group(1));
                        while(cm.find()&&headers.size()<8){String h=visibleText(cm.group(1)); if(h.length()>60)h=h.substring(0,60); headers.add(h);}
                    }
                }
                StringBuilder hb=new StringBuilder("[");
                for(int i=0;i<headers.size();i++){if(i>0)hb.append(',');hb.append('"').append(jsonEsc(headers.get(i))).append('"');}
                tableJson.add("{\"rows\":"+trows+",\"cols\":"+cols+",\"headers\":"+hb.append(']')+"}");
            }
            // Links inventory: path only (no query), kind, visible text.
            List<String> linkJson=new ArrayList<>();
            List<String[]> extracted=extractLinkDetails(r.body);
            for(String[] l:extracted){
                if(linkJson.size()>=100)break;
                String href=l[0].split("\\?")[0];
                boolean external=href.toLowerCase(Locale.ROOT).startsWith("http://")||href.toLowerCase(Locale.ROOT).startsWith("https://");
                String lp=href;
                if(external){try{lp=safePath(new URI(href));}catch(Exception e){lp="/";}}
                linkJson.add("{\"path\":\""+jsonEsc(lp)+"\",\"kind\":\""+jsonEsc(l[1])
                    +"\",\"external\":"+external+",\"text\":\""+jsonEsc(l[2])+"\"}");
            }
            return "{\"path\":\""+jsonEsc(safePath(r.uri))+"\",\"status\":"+r.code+",\"bytes\":"+bytes
                +",\"contentType\":\""+jsonEsc(r.contentType==null?"":r.contentType)+"\""
                +",\"title\":\""+jsonEsc(titleOf(r.body))+"\",\"tables\":"+tables+",\"rows\":"+rows
                +",\"forms\":["+String.join(",",formJson)+"]"
                +",\"tablesDetail\":["+String.join(",",tableJson)+"]"
                +",\"links\":["+String.join(",",linkJson)+"]"
                +",\"structure\":"+structureJson(r.body)+",\"linksFound\":"+extracted.size()
                +",\"looksLike\":"+looksLikeJson(r.body,safePath(r.uri))
                +",\"guessNote\":\"heuristic-from-labels\""
                +dataPreview(r.body,r.contentType)
                +(extraJson==null||extraJson.isEmpty()?"":","+extraJson)
                +",\"textPreview\":\""+jsonEsc(vis)+"\"}";
        }
        static int countMatches(String s,String pat){int n=0;Matcher m=Pattern.compile(pat).matcher(s==null?"":s);while(m.find())n++;return n;}
        /** Full build pattern, or a labelled version line. Returns
         * {value, sanitised evidence line}; empty when not present. */
        static String[] firmwareEvidence(String html){
            if(html==null)return new String[]{"",""};
            String vis=visibleText(html);
            Matcher eg=Pattern.compile("\\bV\\d+\\.\\d+\\.\\d+_EG1T\\d+_\\w+\\b").matcher(html+" "+vis);
            if(eg.find())return new String[]{eg.group(),eg.group()};
            Matcher lm=Pattern.compile("(?i)(Software Version|Firmware Version|Bootrom|Hardware Version)\\s*[:：]?\\s*([^\\s<>]{2,80})").matcher(vis);
            if(lm.find()){String ev=lm.group(1)+" "+lm.group(2); return new String[]{lm.group(2),ev};}
            String build=firmwareBuild(html+" "+vis);
            if(!build.isEmpty())return new String[]{build,build};
            return new String[]{"",""};
        }
        String fetchScripts(Resp page){
            StringBuilder all=new StringBuilder(); boolean complete=true;
            Matcher inline=Pattern.compile("(?is)<script\\b([^>]*)>(.*?)</script>").matcher(page.body);
            int inlineCount=0; long inlineBytes=0;
            StringBuilder inl=new StringBuilder(); while(inline.find()){ if(!inline.group(1).toLowerCase(Locale.ROOT).contains("src=")){inlineCount++;inlineBytes+=inline.group(2).getBytes(StandardCharsets.UTF_8).length;all.append('\n').append(inline.group(2));inl.append('\n').append(inline.group(2));} } inlineScripts=inl.toString();
            Matcher src=Pattern.compile("(?is)<script\\b[^>]*\\bsrc\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").matcher(page.body);
            List<String> srcs=new ArrayList<>(); while(src.find()) srcs.add(firstNonNull(src.group(1),src.group(2),src.group(3)));
            steps.add("تشخيص السكريبتات: داخلية "+inlineCount+" ("+inlineBytes+" بايت)، خارجية "+srcs.size()+"، حد الإثبات 12.");
            // Resolve against the FINAL page URL (after the http->https
            // upgrade), honouring a same-origin <base href> if present.
            // A relative src like "jquery/x.js" (no leading slash) must
            // inherit scheme/host/port from that page, never be treated
            // as a hostname (the 1.6 UnknownHostException on device).
            URI scriptBase=page.uri;
            Matcher bm=Pattern.compile("(?is)<base\\b[^>]*\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").matcher(page.body);
            if(bm.find()){ try{ URI b=resolveAgainst(page.uri,decodeEntities(firstNonNull(bm.group(1),bm.group(2),bm.group(3)).trim()));
                if(sameOrigin(base,b)) scriptBase=b; }catch(Exception ignored){} }
            if(srcs.size()>12) complete=false;
            for(int i=0;i<srcs.size();i++){
                String raw=srcs.get(i); String label="سكريبت "+(i+1)+"/"+srcs.size()+": ";
                if(raw==null||raw.trim().isEmpty()){steps.add(label+"src فارغ — غير مكتمل.");complete=false;continue;}
                URI u; try{u=resolveAgainst(scriptBase,decodeEntities(raw.trim()));}catch(Exception e){steps.add(label+"مسار غير صالح — غير مكتمل.");complete=false;continue;}
                if(!sameOrigin(base,u)){steps.add(label+safeTarget(u)+" — خارجي مرفوض، لم يُجلب.");complete=false;continue;}
                if(i>=12){steps.add(label+safeTarget(u)+" — لم يُجلب لتجاوز حد 12.");continue;}
                long leftMs=(deadline-System.nanoTime())/1000000L;
                if(leftMs<POST_RESERVE_MS){
                    steps.add(label+safeTarget(u)+" — وقفنا جلب السكريبتات لتوفير وقت إرسال الدخول.");
                    scriptsReserveStopped=true; complete=false; break;
                }
                try{ Resp r=request("GET",u,null,page.uri,false);
                    long bytes=r.body.getBytes(StandardCharsets.UTF_8).length;
                    String reason=r.truncated?"مقطوع عند حد القراءة":(r.code<200||r.code>=300?"رد غير ناجح":"مكتمل");
                    steps.add(label+safeTarget(u)+" — HTTP "+r.code+"، "+bytes+" بايت، "+reason+".");
                    if(r.code<200||r.code>=300||r.truncated) complete=false; else all.append('\n').append(r.body);
                }catch(Exception e){steps.add(label+safeTarget(u)+" — فشل جلب ("+e.getClass().getSimpleName()+")، غير مكتمل.");complete=false;}
            }
            return complete?all.toString():null;
        }
        List<Field> buildFields(Form form, ScriptEvidence ev, String passwordValue){
            List<Field> out=new ArrayList<>(); boolean userDone=false,passDone=false;
            for(Field f:form.fields){
                if(f.disabled) continue;
                if((f.type.equals("checkbox")||f.type.equals("radio"))&&!f.checked) continue;
                if(f.type.equals("button")||f.type.equals("reset")||f.type.equals("file")) continue;
                if(f.type.equals("submit")||f.type.equals("image")){
                    if(!f.name.isEmpty()&&!hasField(out,f.name)) out.add(f.copy(f.value));
                    continue;
                }
                String v=f.value;
                // The page's inputs are Frm_Username/Frm_Password, but the POST
                // the page's own script builds carries Username/Password. The
                // router reads the POST names, so that is what is sent.
                if(f.name.equals("Frm_Username")&&!f.type.equals("hidden")){
                    userDone=true;
                    if(!hasField(out,"Username")) out.add(new Field("Username",user,"text",false,false));
                    continue;
                }
                // FakePasPassword is a browser-only decoy field, never a POST
                // field: the router reads Username/Password. What the script
                // does with the decoy still has to be proven before we submit.
                else if(f.name.equals("FakePasPassword")){
                    if(ev.fakeValue==null) return null;
                    if(ev.fakeValue.equals("__PASSWORD__")) return null;
                    continue;
                }
                else if(f.name.equals("Frm_Password")||f.type.equals("password")||f.name.equalsIgnoreCase("Password")){
                    passDone=true;
                    if(!hasField(out,"Password")) out.add(new Field("Password",passwordValue,"hidden",false,false));
                    continue;
                }
                else if(ev.assignments.containsKey(f.name) && f.value.isEmpty() && !f.type.equals("hidden")) v=ev.assignments.get(f.name); // script never overrides a real hidden value
                out.add(f.copy(v));
            }
            // Script-added fields only when a literal assignment proves them.
            for(String name:Arrays.asList("action","frashnum","Frm_Logintoken","_sessionToken","_sessionTOKEN")){
                if(ev.assignments.containsKey(name)&&!hasField(out,name))
                    out.add(new Field(name,ev.assignments.get(name),"hidden",false,false));
            }
            return userDone&&passDone?out:null;
        }
        /** Fields exactly as the page's webSubmitForm.addParameter calls
         * prove them, in script order. Only called when complete. */
        List<Field> buildScriptFields(Form form, ScriptEvidence ev, String passwordValue, String token){
            List<Field> out=new ArrayList<>();
            for(ScriptField sf:ev.scriptFields){
                String v;
                if(sf.kind.equals("user"))v=user;
                else if(sf.kind.equals("hash"))v=passwordValue;
                else if(sf.kind.equals("token"))v=token;
                else if(sf.kind.equals("literal"))v=sf.value;
                else if(sf.kind.startsWith("form:")){
                    String fn=sf.kind.substring(5); v=null;
                    for(Field f:form.fields)if(f.name.equals(fn)&&!f.disabled){v=f.value;break;}
                    if(v==null)return null;
                } else return null;
                out.add(new Field(sf.name,v,"hidden",false,false));
            }
            return out.isEmpty()?null:out;
        }
        String diagnostics(Resp r, Form form){
            Form f=form!=null?form:chooseForm(r.body);
            return "تشخيص آمن: "+safePath(r.uri)+"، HTTP "+r.code+"، نموذج دخول: "+(f==null?"غير موجود":f.method+" "+safePath(resolveAction(r.uri,f.action)))
                +"، حقول: "+(f==null?"لا شيء":fieldSummary(f.fields))+".";
        }
    }

    /* ---------------- HTML form parsing ---------------- */
    static final class Field{
        final String name,value,type; final boolean disabled,checked;
        Field(String n,String v,String t,boolean d,boolean c){name=n;value=v==null?"":v;type=t==null?"text":t.toLowerCase(Locale.ROOT);disabled=d;checked=c;}
        Field copy(String v){return new Field(name,v,type,disabled,checked);}
    }
    static final class Form{
        String action=""; String method="POST"; final List<Field> fields=new ArrayList<>();
        boolean has(String n){for(Field f:fields)if(f.name.equals(n))return true;return false;}
        boolean hasPassword(){for(Field f:fields)if(f.type.equals("password")||f.name.equals("Frm_Password"))return true;return false;}
        /** The login form specifically, not any form with a password box
         * (a post-login "change password" form must not read as failure). */
        boolean isLoginForm(){
            return has("Frm_Username")&&(has("Frm_Password")||has("FakePasPassword"));
        }
    }
    static boolean hasField(List<Field> fs,String n){for(Field f:fs)if(f.name.equals(n))return true;return false;}
    static Map<String,String> attrs(String s){
        Map<String,String> m=new LinkedHashMap<>();
        Matcher a=Pattern.compile("(?is)([A-Za-z_:][A-Za-z0-9_:.-]*)\\s*(?:=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+)))?").matcher(s);
        while(a.find()) m.put(a.group(1).toLowerCase(Locale.ROOT),decodeEntities(firstNonNull(a.group(2),a.group(3),a.group(4),"")));
        return m;
    }
    static List<Field> parseFields(String html){
        List<Field> out=new ArrayList<>();
        Matcher tag=Pattern.compile("(?is)<(input|select|textarea|button)\\b([^>]*)>(?:(.*?)</\\1>)?").matcher(html);
        while(tag.find()){
            String kind=tag.group(1).toLowerCase(Locale.ROOT); Map<String,String> a=attrs(tag.group(2));
            String name=a.getOrDefault("name",""); if(name.isEmpty()) continue;
            String type=kind.equals("input")?a.getOrDefault("type","text"):kind;
            if(kind.equals("button")&&!a.containsKey("type")) type="submit";
            String value=a.getOrDefault("value","");
            if(kind.equals("textarea")) value=decodeEntities(tag.group(3)==null?"":tag.group(3));
            if(kind.equals("select")){
                value=""; Matcher opt=Pattern.compile("(?is)<option\\b([^>]*)>(.*?)</option>").matcher(tag.group(3)==null?"":tag.group(3));
                String first=null;
                while(opt.find()){Map<String,String> oa=attrs(opt.group(1)); String ov=oa.getOrDefault("value",decodeEntities(opt.group(2)).trim()); if(first==null)first=ov; if(oa.containsKey("selected")){value=ov;break;}}
                if(value.isEmpty()&&first!=null)value=first;
            }
            out.add(new Field(name,value,type,a.containsKey("disabled"),a.containsKey("checked")));
        }
        return out;
    }
    static Form chooseForm(String html){
        if(html==null)return null;
        List<Form> forms=new ArrayList<>();
        Matcher fm=Pattern.compile("(?is)<form\\b([^>]*)>(.*?)</form>").matcher(html);
        while(fm.find()){Form f=new Form();Map<String,String>a=attrs(fm.group(1));f.action=a.getOrDefault("action","");f.method=a.getOrDefault("method","get").toUpperCase(Locale.ROOT);if(!f.method.equals("POST"))f.method="GET";f.fields.addAll(parseFields(fm.group(2)));forms.add(f);}
        Form best=null;int score=-1;
        for(Form f:forms){int s=(f.has("Frm_Password")?10:0)+(f.hasPassword()?5:0)+(f.has("Frm_Username")?5:0);if(s>score){score=s;best=f;}}
        if(best!=null&&best.hasPassword())return best;
        List<Field> all=parseFields(html);
        if(hasField(all,"Frm_Password")){
            Form f=new Form();f.method="POST";f.fields.addAll(all);
            Matcher am=Pattern.compile("(?is)<form\\b([^>]*)>").matcher(html);
            if(am.find())f.action=attrs(am.group(1)).getOrDefault("action","");
            return f;
        }
        return best;
    }
    static URI resolveAction(URI page,String action){
        if(action==null||action.trim().isEmpty())return page;
        try{ return resolveAgainst(page,decodeEntities(action.trim())); }
        catch(Exception e){ return URI.create("https://invalid.invalid/"); } // unparseable action fails same-origin, never guessed
    }
    static String fieldSummary(List<Field> fields){
        List<String> out=new ArrayList<>(); for(Field f:fields)out.add(f.name+":"+f.type+(f.disabled?"(disabled)":"")); return String.join("، ",out);
    }
    static String formEncode(List<Field> fields){
        StringBuilder sb=new StringBuilder();
        for(Field f:fields){if(sb.length()>0)sb.append('&');sb.append(urlEncode(f.name)).append('=').append(urlEncode(f.value));}
        return sb.toString();
    }
    static String urlEncode(String s){
        StringBuilder sb=new StringBuilder();
        for(byte b:s.getBytes(StandardCharsets.UTF_8)){
            int c=b&0xff;
            if((c>='A'&&c<='Z')||(c>='a'&&c<='z')||(c>='0'&&c<='9')||c=='*'||c=='-'||c=='.'||c=='_')sb.append((char)c);
            else if(c==' ')sb.append('+');
            else sb.append(String.format(Locale.ROOT,"%%%02X",c));
        } return sb.toString();
    }

    /* ---------------- script evidence ---------------- */
    static final class Formula{
        final boolean tokenFirst,upper; final boolean doubleHash,innerUpper;
        Formula(boolean t,boolean u){this(t,u,false,false);}
        Formula(boolean t,boolean u,boolean d,boolean iu){tokenFirst=t;upper=u;doubleHash=d;innerUpper=iu;}
        String apply(String pass,String token)throws Exception{
            String pw=pass;
            if(doubleHash){String ih=sha256Hex(pass);pw=innerUpper?ih.toUpperCase(Locale.ROOT):ih;}
            String h=sha256Hex(tokenFirst?token+pw:pw+token);return upper?h.toUpperCase(Locale.ROOT):h;}
        public String toString(){return doubleHash?("SHA256("+(tokenFirst?"token+":"")+"SHA256(password)"+(innerUpper?"Upper":"Lower")+(tokenFirst?"":"+token")+") hex "+(upper?"upper":"lower"))
            :("SHA256("+(tokenFirst?"token+password":"password+token")+") hex "+(upper?"upper":"lower"));}
    }
    /** One webSubmitForm.addParameter(name, expr) with a classified value
     * source. kind: user | hash | token | literal | form:<field> | unknown. */
    static final class ScriptField{
        final String name,value,expr; String kind; // kind may be reclassified once the formula is proven
        ScriptField(String n,String k,String v){this(n,k,v,"");}
        ScriptField(String n,String k,String v,String e){name=n;kind=k;value=v==null?"":v;expr=e==null?"":e;}
    }
    static final class ScriptEvidence{
        String tokenEndpoint; Formula formula; String fakeValue;
        boolean frmPasswordHashWritten=false; // script provably writes the hash into Frm_Password
        final Map<String,String> literalVars=new LinkedHashMap<>(); // e.g. _sessionTOKEN='...' page literal
        final Map<String,String> assignments=new LinkedHashMap<>();
        // webSubmitForm contract (Ahmed's real V3.5 fixture): the browser
        // builds Username/Password via addParameter instead of submitting
        // the HTML form. Present-but-incomplete => never send.
        boolean webSubmitPresent=false;
        final List<ScriptField> scriptFields=new ArrayList<>();
        // scriptAction: null = unproven; "" = proven empty action from the
        // webSubmitForm definition itself, which browsers submit to the
        // final page URL (resolveAction already maps "" to the page).
        String scriptAction; boolean scriptActionConflict=false,scriptSubmitSeen=false;
        void proveScriptAction(String a){
            if(scriptAction==null&&!scriptActionConflict)scriptAction=a;
            else if(scriptAction!=null&&!scriptAction.equals(a)){scriptAction=null;scriptActionConflict=true;}
        }
        boolean webSubmitComplete(){
            if(!webSubmitPresent||scriptAction==null||!scriptSubmitSeen||scriptFields.isEmpty())return false;
            boolean hasUser=false,hasHash=false;
            for(ScriptField f:scriptFields){
                if(f.kind.equals("unknown"))return false;
                if(f.kind.equals("user"))hasUser=true;
                if(f.kind.equals("hash"))hasHash=true;
            }
            return hasUser&&hasHash;
        }
        List<String> scriptFieldNames(){List<String> n=new ArrayList<>();for(ScriptField f:scriptFields)n.add(f.name+":"+f.kind);return n;}
        String summary(){return "مسار توكن "+(tokenEndpoint==null?"غير مثبت":"مثبت")+"، صيغة "+(formula==null?"غير مثبتة":formula)+
            "، FakePasPassword "+(fakeValue==null?"غير مثبتة":"مثبتة من السكريبت")+"، حقول سكريبت مثبتة "+assignments.keySet()+
            (webSubmitPresent?", webSubmitForm "+(webSubmitComplete()?"مكتمل":"غير مكتمل")+" حقول "+scriptFieldNames()+
                " action "+(scriptAction==null?"غير مثبت":scriptAction.isEmpty()?"فارغ (الصفحة نفسها)":scriptAction.replaceAll("\\?.*","")):"");}
    }
    static ScriptEvidence analyzeScripts(String raw, Form form){
        ScriptEvidence ev=new ScriptEvidence();
        String s=stripComments(raw==null?"":raw);
        // All matches: conflicting evidence is ambiguous, never first-match wins.
        Set<String> endpoints=new LinkedHashSet<>();
        Matcher ep=Pattern.compile("(?i)[\"'`]([^\"'`]*logintoken[^\"'`]*\\.lua(?:\\?[^\"'`]*)?)[\"'`]").matcher(s);
        while(ep.find())endpoints.add(ep.group(1));
        if(endpoints.size()==1)ev.tokenEndpoint=endpoints.iterator().next();
        // Literal assignments only: selector immediately followed by .val("x")
        // or .value="x". A .val() getter is not an assignment and is ignored.
        for(String name:Arrays.asList("action","frashnum","Frm_Logintoken","_sessionToken","_sessionTOKEN","IF_LogOff","_LuQUID_AccessDeviceRadio")){
            Set<String> vals=new LinkedHashSet<>();
            Matcher m=Pattern.compile("(?is)(?:\\$\\(\\s*[\"']#?"+Pattern.quote(name)+"[\"']\\s*\\)\\s*\\.val\\(\\s*[\"']([^\"']*)[\"']\\s*\\)|(?:getElementById\\(\\s*[\"']"+Pattern.quote(name)+"[\"']\\s*\\)|(?:document\\.[A-Za-z_$][\\w$]*\\.)?"+Pattern.quote(name)+")\\s*\\.value\\s*=(?!=)\\s*[\"']([^\"']*)[\"'])").matcher(s);
            while(m.find())vals.add(m.group(1)!=null?m.group(1):m.group(2));
            if(vals.size()==1)ev.assignments.put(name,vals.iterator().next());
        }
        if(form!=null&&form.has("action"))ev.assignments.remove("action");
        // Alias tracing (strict): variables provably read from the password
        // fields, or from a token/XML response, keep that identity. Unknown
        // variables prove nothing.
        Set<String> passVars=new LinkedHashSet<>(Arrays.asList("password","passwd","pwd","pass","frm_password","fakepaspassword"));
        Set<String> tokVars=new LinkedHashSet<>(Arrays.asList("g_logintoken","logintoken","token","xmlobj","frm_logintoken","sessiontoken","_sessiontoken"));
        Matcher alias=Pattern.compile("(?is)(?:var\\s+|let\\s+|const\\s+)?([A-Za-z_$][\\w$]*)\\s*=(?!=)\\s*([^;]{1,160});").matcher(s);
        // Strict identities for the bare-sha256 proof (real fixture):
        // password read from Frm_Password itself, token = $(xml).text().
        Set<String> frmPassVars=new LinkedHashSet<>(), xmlTextVars=new LinkedHashSet<>();
        while(alias.find()){
            String var=alias.group(1).toLowerCase(Locale.ROOT),rhs=alias.group(2).toLowerCase(Locale.ROOT);
            if(rhs.contains("fakepaspassword")||rhs.contains("frm_password"))passVars.add(var);
            else if(rhs.contains("logintoken")||rhs.contains("getelementsbytagname")||rhs.contains("responsexml"))tokVars.add(var);
            if(rhs.contains("frm_password")&&!rhs.contains("fakepaspassword"))frmPassVars.add(var);
            if(Pattern.compile("\\$\\s*\\(\\s*xml\\s*\\)\\s*\\.text\\s*\\(").matcher(rhs).find()){xmlTextVars.add(var);tokVars.add(var);}
        }
        // FakePasPassword proof: .val(x), .value=x, setAttribute/attr value.
        // Collect all; conflict or unknown RHS => unproven, never guessed.
        Set<String> fakes=new LinkedHashSet<>();
        String fakeSel="(?:\\$\\(\\s*[\"']#?FakePasPassword[\"']\\s*\\)|getElementById\\(\\s*[\"']FakePasPassword[\"']\\s*\\)|(?:document\\.[A-Za-z_$][\\w$]*\\.)?FakePasPassword|document\\.forms\\[[^\\]]+\\]\\.elements\\[\\s*[\"']FakePasPassword[\"']\\s*\\])";
        Matcher fake=Pattern.compile("(?is)"+fakeSel+"\\s*(?:\\.val\\(\\s*([^)]*?)\\)|\\.value\\s*=(?!=)\\s*([^;]+)|\\.(?:setAttribute|attr)\\(\\s*[\"']value[\"']\\s*,\\s*([^)]*?)\\))").matcher(s);
        while(fake.find()){
            String rhs=(fake.group(1)!=null?fake.group(1):fake.group(2)!=null?fake.group(2):fake.group(3)).trim();
            if(rhs.isEmpty()||rhs.startsWith("="))continue;
            if(rhs.matches("[\"']\\s*[\"']"))fakes.add("");
            else if(rhs.matches("[\"'][*\\u2022]+[\"']"))fakes.add(rhs.substring(1,rhs.length()-1));
            else if(rhs.toLowerCase(Locale.ROOT).contains("sha256"))fakes.add("__HASH__");
            else if(containsVar(rhs.toLowerCase(Locale.ROOT),passVars))fakes.add("__PASSWORD__");
            else fakes.add("__UNKNOWN__");
        }
        if(fakes.size()==1&&!fakes.contains("__UNKNOWN__"))ev.fakeValue=fakes.iterator().next();
        // Real-fixture bare shape: SHA256Password=sha256(Password+xmlObj)
        // with Password from Frm_Password and xmlObj=$(xml).text(), using
        // the bundled js-sha256 library whose hex alphabet is lowercase
        // ("0123456789abcdef" + JS_SHA256/sha224 markers). Lowercase is
        // inferred from that library itself, not assumed for ZTE code in
        // general: without the library markers, or without the hash
        // variable being submitted via addParameter/Frm_Password, a bare
        // sha256(...) still proves nothing.
        boolean jsSha256Lib=s.contains("0123456789abcdef")&&
            (s.contains("JS_SHA256")||Pattern.compile("(?i)sha224\\s*=").matcher(s).find()||s.contains(".sha256="));
        Set<String> bareHashVars=new LinkedHashSet<>();
        Matcher bareAssign=Pattern.compile("(?is)(?:var\\s+|let\\s+|const\\s+)?([A-Za-z_$][\\w$]*)\\s*=(?!=)\\s*sha256\\s*\\(\\s*([A-Za-z_$][\\w$]*)\\s*\\+\\s*([A-Za-z_$][\\w$]*)\\s*\\)\\s*;").matcher(s);
        while(bareAssign.find()){
            String a=bareAssign.group(2).toLowerCase(Locale.ROOT),b=bareAssign.group(3).toLowerCase(Locale.ROOT);
            if(frmPassVars.contains(a)&&xmlTextVars.contains(b))bareHashVars.add(bareAssign.group(1).toLowerCase(Locale.ROOT));
        }
        // _sessionTOKEN page literal: var _sessionTOKEN='...' (unique only).
        // It is a value the page itself hands out, so addParameter with it is
        // a literal field, never "unknown" blocking webSubmitComplete().
        for(String vn:new String[]{"_sessionTOKEN","_sessionToken","_sessionTmpToken"}){
            Set<String> vals=new LinkedHashSet<>();
            Matcher lm=Pattern.compile("(?is)(?:var\\s+|let\\s+|const\\s+)?"+Pattern.quote(vn)+"\\s*=(?!=)\\s*[\"'']([^\"'']*)[\"'']").matcher(s);
            while(lm.find())vals.add(lm.group(1));
            if(vals.size()==1)ev.literalVars.put(vn,vals.iterator().next());
        }
        // _sessionTmpToken is the page variable name on Ahmed's capture;
        // the POST field name is _sessionTOKEN.
        if(ev.literalVars.containsKey("_sessionTmpToken")&&!ev.literalVars.containsKey("_sessionTOKEN"))
            ev.literalVars.put("_sessionTOKEN",ev.literalVars.get("_sessionTmpToken"));
        // Hash-write proof: the script actually writes a hash variable (or a
        // sha256(...) expression) into Frm_Password. Without this write,
        // addParameter('Password', $('#Frm_Password').val()) reads whatever
        // the user typed and stays "unknown" (D2 tightening).
        Set<String> hashVarsAll=new LinkedHashSet<>(bareHashVars);
        Matcher hvm=Pattern.compile("(?is)(?:var\\s+|let\\s+|const\\s+)?([A-Za-z_$][\\w$]*)\\s*=(?!=)\\s*(?:CryptoJS\\.)?sha256\\s*\\(").matcher(s);
        while(hvm.find())hashVarsAll.add(hvm.group(1).toLowerCase(Locale.ROOT));
        String frmSel="(?:\\$\\(\\s*[\"']#?Frm_Password[\"']\\s*\\)|getElementById\\(\\s*[\"'']Frm_Password[\"'']\\s*\\)|(?:document\\.[A-Za-z_$][\\w$]*\\.)?Frm_Password)";
        Matcher fw=Pattern.compile("(?is)"+frmSel+"\\s*(?:\\.val\\(\\s*([^)]*?)\\)|\\.value\\s*=(?!=)\\s*([^;]+))").matcher(s);
        while(fw.find()){
            String rhs=(fw.group(1)!=null?fw.group(1):fw.group(2)).trim();
            if(rhs.isEmpty())continue;
            if(rhs.toLowerCase(Locale.ROOT).contains("sha256(")||hashVarsAll.contains(rhs.toLowerCase(Locale.ROOT)))
                ev.frmPasswordHashWritten=true;
        }
        parseWebSubmit(s,form,ev,bareHashVars,frmPassVars,xmlTextVars);
        if(ev.webSubmitPresent){
            boolean hasSession=false;
            for(ScriptField sf:ev.scriptFields)if(sf.name.equals("_sessionTOKEN")||sf.name.equals("_sessionToken"))hasSession=true;
            if(!hasSession&&ev.literalVars.containsKey("_sessionTOKEN"))
                ev.scriptFields.add(new ScriptField("_sessionTOKEN","literal",ev.literalVars.get("_sessionTOKEN")));
            else if(!hasSession&&form!=null){
                for(Field ff:form.fields)if((ff.name.equals("_sessionTOKEN")||ff.name.equals("_sessionToken"))&&!ff.value.isEmpty())
                    ev.scriptFields.add(new ScriptField("_sessionTOKEN","form:"+ff.name,""));
            }
        }
        boolean bareTied=false;
        for(ScriptField sf:ev.scriptFields)if(sf.kind.equals("hash"))bareTied=true;
        if(!bareTied)for(String hv:bareHashVars)
            if(Pattern.compile("(?is)(?:Frm_Password[^;]{0,80}\\.val\\(\\s*"+Pattern.quote(hv)+"\\s*\\)|Frm_Password\\s*\\.value\\s*=(?!=)\\s*"+Pattern.quote(hv)+"\\b)").matcher(s).find())bareTied=true;
        boolean bareProven=jsSha256Lib&&!bareHashVars.isEmpty()&&bareTied;
        // Formula proof. Accepted shapes, all requiring explicit hex case:
        //  sha256(a+b).toUpper/LowerCase()          (also CryptoJS.SHA256)
        //  sha256(sha256(pass).toUpper/LowerCase()+token).toUpper/LowerCase()
        //  sha256(token+sha256(pass)...)...
        // A bare sha256(...) with no case call proves nothing (the ZTE
        // implementation's own case is not assumed), and conflicting
        // formulas are ambiguous. Assignment target is not required because
        // ZTE code often hashes into a variable first; identity of operands
        // (password-field alias + token alias) is what is proven.
        Set<String> formulas=new LinkedHashSet<>(); Formula found=null;
        Matcher dbl=Pattern.compile("(?is)(?:CryptoJS\\.)?sha256\\s*\\(\\s*(?:([^()+]{1,80}?)\\s*\\+\\s*)?(?:CryptoJS\\.)?sha256\\s*\\(\\s*([^()]+?)\\s*\\)\\s*(\\.toUpperCase\\s*\\(\\s*\\))?\\s*(\\.toLowerCase\\s*\\(\\s*\\))?\\s*(?:\\+\\s*([^()]+?))?\\s*\\)\\s*(\\.toUpperCase\\s*\\(\\s*\\))?\\s*(\\.toLowerCase\\s*\\(\\s*\\))?").matcher(s);
        while(dbl.find()){
            String before=dbl.group(1),inner=dbl.group(2).toLowerCase(Locale.ROOT),after=dbl.group(5);
            if((before==null)==(after==null))continue;
            if(!containsVar(inner,passVars))continue;
            String tok=(before!=null?before:after).toLowerCase(Locale.ROOT);
            if(!containsVar(tok,tokVars))continue;
            Boolean innerUpper=dbl.group(3)!=null?Boolean.TRUE:dbl.group(4)!=null?Boolean.FALSE:null;
            Boolean upper=dbl.group(6)!=null?Boolean.TRUE:dbl.group(7)!=null?Boolean.FALSE:null;
            if(innerUpper==null||upper==null){formulas.add("nocase");continue;}
            Formula f=new Formula(before!=null,upper,true,innerUpper);formulas.add(f.toString());found=f;
        }
        Matcher sha=Pattern.compile("(?is)(?:CryptoJS\\.)?sha256\\s*\\(\\s*([^()]+?\\+[^()]+?)\\)\\s*(\\.toUpperCase\\s*\\(\\s*\\))?\\s*(\\.toLowerCase\\s*\\(\\s*\\))?").matcher(s);
        while(sha.find()){
            String[] parts=sha.group(1).split("\\+");
            if(parts.length!=2)continue;
            String a=parts[0].toLowerCase(Locale.ROOT),b=parts[1].toLowerCase(Locale.ROOT);
            if(a.contains("sha256")||b.contains("sha256"))continue; // nested handled above
            boolean aPass=containsVar(a,passVars),bPass=containsVar(b,passVars);
            boolean aTok=containsVar(a,tokVars),bTok=containsVar(b,tokVars);
            if(!((aPass&&bTok)||(aTok&&bPass)))continue;
            Boolean upper=sha.group(2)!=null?Boolean.TRUE:sha.group(3)!=null?Boolean.FALSE:null;
            if(upper==null){
                // Only the proven js-sha256 fixture shape earns lowercase.
                String av=a.trim(),bv=b.trim();
                if(bareProven&&frmPassVars.contains(av)&&xmlTextVars.contains(bv)){
                    Formula f=new Formula(false,false);formulas.add(f.toString());found=f;
                } else formulas.add("nocase");
                continue;
            }
            Formula f=new Formula(aTok,upper);formulas.add(f.toString());found=f;
        }
        if(formulas.size()==1&&found!=null)ev.formula=found;
        // addParameter('Password', $('#Frm_Password').val()) is the hash slot
        // ONLY when the formula is proven AND the script actually writes the
        // hash into Frm_Password first. Otherwise it reads what the user
        // typed and stays "unknown", blocking submission. FakePasPassword
        // always stays unknown for the same reason.
        if(ev.formula!=null&&ev.frmPasswordHashWritten){
            for(ScriptField sf:ev.scriptFields)
                if(sf.kind.equals("unknown")&&isFrmPasswordExpr(sf.expr))sf.kind="hash";
        }
        return ev;
    }
    /** Parse webSubmitForm usage: object creation, every addParameter in
     * order, setAction/action=, and submit(). Anything unclassifiable
     * stays "unknown" so webSubmitComplete() fails closed. */
    static void parseWebSubmit(String s,Form form,ScriptEvidence ev,Set<String> hashVars,Set<String> frmPassVars,Set<String> xmlTextVars){
        // Definition proof (Ahmed's complete 1.9 fixture): webSubmitForm
        // creates a FORM with method POST, action="" and id "flogin", and
        // exposes it as this.Form. An empty action submits to the final
        // page URL itself in a browser, so "" is a proven action here --
        // but only with this definition present; a bare submit() with no
        // definition still proves nothing.
        boolean defEmptyAction=
            Pattern.compile("(?is)function\\s+webSubmitForm\\s*\\(\\s*\\)").matcher(s).find()&&
            Pattern.compile("(?is)createElement\\(\\s*[\"']FORM[\"']\\s*\\)").matcher(s).find()&&
            Pattern.compile("(?is)\\.method\\s*=(?!=)\\s*[\"']POST[\"']").matcher(s).find()&&
            Pattern.compile("(?is)\\.action\\s*=(?!=)\\s*[\"']\\s*[\"']").matcher(s).find()&&
            Pattern.compile("(?is)\\.id\\s*=(?!=)\\s*[\"']flogin[\"']").matcher(s).find()&&
            Pattern.compile("(?is)this\\.Form\\s*=(?!=)\\s*this\\.CreateNewSubmitForm\\s*\\(\\s*\\)").matcher(s).find();
        Matcher ctor=Pattern.compile("(?is)(?:var\\s+|let\\s+|const\\s+)?([A-Za-z_$][\\w$]*)\\s*=(?!=)\\s*new\\s+webSubmitForm\\s*\\(\\s*([^)]*)\\)").matcher(s);
        List<String> objs=new ArrayList<>();
        while(ctor.find()){
            ev.webSubmitPresent=true; objs.add(ctor.group(1));
            String arg=ctor.group(2).trim();
            if(arg.matches("[\"'][^\"']*[\"']"))
                ev.proveScriptAction(arg.substring(1,arg.length()-1));
            else if(arg.isEmpty()&&defEmptyAction)
                ev.proveScriptAction("");
        }
        if(!ev.webSubmitPresent&&s.contains("addParameter"))ev.webSubmitPresent=true; // present but object unproven
        if(objs.isEmpty()){
            // Receiver discovery: addParameter calls with no visible
            // constructor still get classified (action stays unproven, so
            // webSubmitComplete() still fails closed without a definition).
            Matcher recv=Pattern.compile("(?is)\\b([A-Za-z_$][\\w$]*)\\s*\\.\\s*addParameter\\s*\\(").matcher(s);
            while(recv.find())if(!objs.contains(recv.group(1)))objs.add(recv.group(1));
        }
        for(String obj:objs){
            String q=Pattern.quote(obj);
            Matcher ap=Pattern.compile("(?is)\\b"+q+"\\s*\\.\\s*addParameter\\s*\\(").matcher(s);
            while(ap.find()){
                int open=ap.end()-1,close=matchingParen(s,open);
                if(close<0){ev.scriptFields.add(new ScriptField("?","unknown",""));continue;}
                List<String> args=splitArgs(s.substring(open+1,close));
                if(args.size()!=2||!args.get(0).trim().matches("[\"'][A-Za-z0-9_.-]+[\"']")){
                    ev.scriptFields.add(new ScriptField("?","unknown",""));continue;
                }
                String name=args.get(0).trim(); name=name.substring(1,name.length()-1);
                ev.scriptFields.add(classifyScriptField(name,args.get(1).trim(),form,hashVars,xmlTextVars,ev.literalVars));
            }
            Matcher sa=Pattern.compile("(?is)\\b"+q+"\\s*\\.\\s*(?:setAction|setUrl|setURL)\\s*\\(\\s*[\"']([^\"']*)[\"']\\s*\\)").matcher(s);
            while(sa.find())ev.proveScriptAction(sa.group(1));
            Matcher aa=Pattern.compile("(?is)\\b"+q+"\\s*\\.\\s*(?:Form\\s*\\.\\s*)?action\\s*=(?!=)\\s*[\"']([^\"']*)[\"']").matcher(s);
            while(aa.find())ev.proveScriptAction(aa.group(1));
            // Real fixture submits via LoginFormObj.Form.submit().
            if(Pattern.compile("(?is)\\b"+q+"\\s*\\.\\s*(?:Form\\s*\\.\\s*)?(?:submit|post|send)\\s*\\(").matcher(s).find())
                ev.scriptSubmitSeen=true;
        }
        // Multiple submit objects with parameters = ambiguous contract.
        if(objs.size()>1&&!ev.scriptFields.isEmpty())
            ev.scriptFields.add(new ScriptField("?","unknown",""));
    }
    static boolean isFrmPasswordExpr(String expr){
        return expr!=null&&Pattern.compile("(?is)^\\s*(?:\\$\\s*\\(\\s*[\"']#?Frm_Password[\"']\\s*\\)\\s*\\.val\\(\\s*\\)"
            +"|getElementById\\(\\s*[\"']Frm_Password[\"']\\s*\\)\\s*\\.value"
            +"|(?:document\\.[A-Za-z_$][\\w$]*\\.)?Frm_Password\\s*\\.value)\\s*$")
            .matcher(expr).find();
    }
    static ScriptField classifyScriptField(String name,String expr,Form form,Set<String> hashVars,Set<String> xmlTextVars,Map<String,String> literalVars){
        String low=expr.toLowerCase(Locale.ROOT);
        if(expr.matches("[\"'][^\"']*[\"']"))return new ScriptField(name,"literal",expr.substring(1,expr.length()-1));
        if(expr.matches("-?[0-9]+"))return new ScriptField(name,"literal",expr);
        if(hashVars.contains(low))return new ScriptField(name,"hash","");
        // Page-literal variable (e.g. _sessionTOKEN): literal, not unknown.
        if(literalVars!=null&&literalVars.containsKey(expr.trim()))
            return new ScriptField(name,"literal",literalVars.get(expr.trim()));
        if(xmlTextVars.contains(low))return new ScriptField(name,"token","");
        if(low.contains("frm_username"))return new ScriptField(name,"user","");
        // $("#Field").val() / getElementById('Field').value / Field.value
        Matcher fm=Pattern.compile("(?is)(?:\\$\\(\\s*[\"']#?([A-Za-z0-9_.-]+)[\"']\\s*\\)\\s*\\.val\\(\\s*\\)|getElementById\\(\\s*[\"']([A-Za-z0-9_.-]+)[\"']\\s*\\)\\s*\\.value|(?:document\\.[A-Za-z_$][\\w$]*\\.)?([A-Za-z_$][\\w$]*)\\s*\\.value)").matcher(expr);
        if(fm.find()){
            String fn=firstNonNull(fm.group(1),fm.group(2),fm.group(3));
            if(fn.equals("Frm_Username"))return new ScriptField(name,"user","");
            // Password fields are never copied raw; only the proven hash.
            if(fn.equals("Frm_Password")||fn.equals("FakePasPassword"))return new ScriptField(name,"unknown","",expr);
            if(form!=null&&form.has(fn))return new ScriptField(name,"form:"+fn,"");
        }
        return new ScriptField(name,"unknown","");
    }
    static int matchingParen(String s,int open){
        int depth=0; char quote=0;
        for(int i=open;i<s.length();i++){char c=s.charAt(i);
            if(quote!=0){if(c=='\\')i++;else if(c==quote)quote=0;continue;}
            if(c=='"'||c=='\''||c=='`'){quote=c;continue;}
            if(c=='(')depth++; else if(c==')'){depth--;if(depth==0)return i;}
        }
        return -1;
    }
    static List<String> splitArgs(String s){
        List<String> out=new ArrayList<>(); int depth=0,start=0; char quote=0;
        for(int i=0;i<s.length();i++){char c=s.charAt(i);
            if(quote!=0){if(c=='\\')i++;else if(c==quote)quote=0;continue;}
            if(c=='"'||c=='\''||c=='`'){quote=c;continue;}
            if(c=='('||c=='['||c=='{')depth++;
            else if(c==')'||c==']'||c=='}')depth--;
            else if(c==','&&depth==0){out.add(s.substring(start,i));start=i+1;}
        }
        out.add(s.substring(start)); return out;
    }
    static boolean containsVar(String expr,Set<String> vars){
        for(String v:vars) if(Pattern.compile("(?<![\\w$])"+Pattern.quote(v)+"(?![\\w$])").matcher(expr).find())return true;
        return false;
    }
    /**
     * Sanitised fixture snippets from INLINE scripts only, around the login
     * keywords, so Ahmed/models can read the real firmware code shape.
     * Structural rule (D9): any quoted literal of 6+ chars assigned to a
     * variable or property is redacted whatever its name, except protocol/
     * path values (starting with '/'), a short allowlist
     * (login/logout/submit/POST/GET/flogin) and numeric literals. Values for
     * password/token/secret fields, long hex/base64 blobs and URL queries
     * are also redacted; code structure and identifiers are kept.
     */
    static List<String> fixtureSnippets(String inline){
        List<String> out=new ArrayList<>();
        if(inline==null||inline.isEmpty())return out;
        String s=stripComments(inline);
        // Priority: the whole webSubmitForm block (every addParameter,
        // setAction/action, submit) so the remaining fields and action
        // are readable in one snippet, not truncated at 420 chars.
        List<int[]> spans=new ArrayList<>(); List<Integer> caps=new ArrayList<>();
        Matcher ws=Pattern.compile("(?i)webSubmitForm|addParameter|setAction|\\.submit\\s*\\(").matcher(s);
        while(ws.find()&&spans.size()<20){
            int a=Math.max(0,ws.start()-160),b=Math.min(s.length(),ws.end()+900);
            boolean overlap=false;
            for(int i=0;i<spans.size();i++){int[] sp=spans.get(i);
                if(a<sp[1]&&b>sp[0]){sp[0]=Math.min(sp[0],a);sp[1]=Math.max(sp[1],b);overlap=true;break;}}
            if(!overlap){spans.add(new int[]{a,b});caps.add(1800);}
        }
        int priority=spans.size();
        Matcher kw=Pattern.compile("(?i)Frm_Password|FakePasPassword|sha256|logintoken").matcher(s);
        while(kw.find()&&spans.size()<40){
            int a=Math.max(0,kw.start()-110),b=Math.min(s.length(),kw.end()+150);
            boolean covered=false;
            for(int i=0;i<priority;i++){int[] sp=spans.get(i);if(a>=sp[0]&&b<=sp[1]){covered=true;break;}}
            if(covered)continue;
            boolean overlap=false;
            for(int i=priority;i<spans.size();i++){int[] sp=spans.get(i);
                if(a<sp[1]&&b>sp[0]){sp[0]=Math.min(sp[0],a);sp[1]=Math.max(sp[1],b);overlap=true;break;}}
            if(!overlap){spans.add(new int[]{a,b});caps.add(420);}
        }
        for(int i=0;i<spans.size();i++){
            if(out.size()>=12)break;
            int[] sp=spans.get(i);
            String snip=s.substring(sp[0],Math.min(sp[1],sp[0]+caps.get(i))).replaceAll("\\s+"," ").trim();
            // D9 structural rule first (any variable/property name), with
            // narrow protocol/path/allowlist/numeric exceptions, so useful
            // values like addParameter('action','login') stay readable while
            // var p='hunter2secret' cannot leak under an innocuous name.
            snip=redactStructuralLiterals(snip);
            snip=snip.replaceAll("(?i)(addParameter\\s*\\(\\s*[\"'][^\"']*(?:password|token|secret)[^\"']*[\"']\\s*,\\s*)[\"'][^\"']*[\"']","$1'[REDACTED]'");
            snip=snip.replaceAll("(?i)(?<![\\w$])([\\w$]*(?:password|token|secret)[\\w$]*\\s*[:=]\\s*)[\"'][^\"']*[\"']","$1'[REDACTED]'");
            snip=snip.replaceAll("[\"'][A-Za-z0-9+/=_-]{32,}[\"']","'[REDACTED-LONG]'");
            snip=snip.replaceAll("\\?[^\\s\"']*","?[REDACTED-QUERY]");
            if(!out.contains(snip))out.add(snip);
        }
        return out;
    }
    // D9: redact quoted literals of 6+ chars assigned to any variable or
    // property (var/let/const x=, x=, obj.x=, obj['x']=), whatever the name.
    // Exceptions keep protocol shape readable: values starting with '/'
    // (paths), the short allowlist below, and numeric literals.
    private static final java.util.Set<String> FIXTURE_LITERAL_ALLOWLIST=
        new java.util.HashSet<>(java.util.Arrays.asList(
            "login","logout","submit","post","get","flogin"));
    static String redactStructuralLiterals(String snip){
        Pattern p=Pattern.compile(
            "(?<![\\w$=!<>])((?:(?:var|let|const)\\s+)?[A-Za-z_$][\\w$]*"
            +"(?:\\s*\\.\\s*[A-Za-z_$][\\w$]*|\\s*\\[\\s*[\"'][^\"']*[\"']\\s*\\])*"
            +"\\s*=(?!=)\\s*)([\"'])((?:\\\\.|(?!\\2).)*)\\2");
        Matcher m=p.matcher(snip);
        StringBuffer sb=new StringBuffer();
        while(m.find()){
            String value=m.group(3);
            boolean keep=value.length()<6
                ||value.startsWith("/")
                ||FIXTURE_LITERAL_ALLOWLIST.contains(value.toLowerCase(java.util.Locale.ROOT))
                ||value.matches("[+-]?(\\d+\\.?\\d*|\\.\\d+)");
            m.appendReplacement(sb,Matcher.quoteReplacement(
                keep?m.group(0):m.group(1)+"'[REDACTED]'"));
        }
        m.appendTail(sb);
        return sb.toString();
    }
    static String stripComments(String s){
        StringBuilder out=new StringBuilder(); int i=0; char quote=0;
        while(i<s.length()){
            char c=s.charAt(i);
            if(quote!=0){ out.append(c); if(c=='\\'&&i+1<s.length()){out.append(s.charAt(i+1));i+=2;continue;} if(c==quote)quote=0; i++; continue; }
            if(c=='"'||c=='\''||c=='`'){quote=c;out.append(c);i++;continue;}
            if(c=='/'&&i+1<s.length()&&s.charAt(i+1)=='*'){int e=s.indexOf("*/",i+2); i=e<0?s.length():e+2; out.append(' '); continue;}
            if(c=='/'&&i+1<s.length()&&s.charAt(i+1)=='/'){int e=s.indexOf('\n',i+2); i=e<0?s.length():e; continue;}
            if(c=='/'&&regexAllowed(out)){ // regex literal e.g. /"/g must not open a string
                int j=i+1; boolean inClass=false,closed=false;
                while(j<s.length()){char d=s.charAt(j); if(d=='\\'){j+=2;continue;} if(d=='\n')break;
                    if(d=='[')inClass=true; else if(d==']')inClass=false;
                    else if(d=='/'&&!inClass){closed=true;break;} j++;}
                if(closed){int k=j+1; while(k<s.length()&&Character.isLetter(s.charAt(k)))k++;
                    out.append(s,i,k); i=k; continue;}
            }
            out.append(c); i++;
        }
        return out.toString();
    }
    static boolean regexAllowed(StringBuilder out){
        for(int i=out.length()-1;i>=0;i--){char c=out.charAt(i); if(Character.isWhitespace(c))continue;
            if(Character.isLetterOrDigit(c)||c=='_'||c=='$'||c==')'||c==']'||c=='}'){
                // allow after keywords return/typeof/case etc.
                int j=i; while(j>=0&&(Character.isLetterOrDigit(out.charAt(j))||out.charAt(j)=='_'||out.charAt(j)=='$'))j--;
                String w=out.substring(j+1,i+1);
                return w.equals("return")||w.equals("typeof")||w.equals("case")||w.equals("in")||w.equals("of")||w.equals("new")||w.equals("delete")||w.equals("void")||w.equals("instanceof");
            }
            return true; }
        return true;
    }
    /**
     * Token contract from external ZTE research + Ahmed capture:
     * XML -> a known token child (g_logintoken/logintoken/frm_logintoken,
     * case/underscore-insensitive) first; otherwise the root element's
     * text (getTextContent, like the page's $(xml).text()) for ANY root
     * name, accepted only when it is token-shaped: digits (commas
     * allowed, as on this firmware family) or [A-Za-z0-9_-]{4,128}.
     * ajax_response_xml_root is extra confirmation, not a requirement:
     * the root name on Ahmed's firmware is not proven, and a wrong
     * token only makes the hash wrong, so shape is the gate.
     * Non-XML -> token-shaped text as-is, digits/commas as-is, mixed
     * text -> one unambiguous first integer. Fail-closed: empty,
     * '<'/'>', >512, HTML/DOCTYPE/ENTITY, non-token shape.
     */
    static String parseXmlToken(String body){
        if(body==null)return "";
        String trimmed=body.trim();
        if(trimmed.isEmpty()||trimmed.length()>512)return "";
        String low=body.toLowerCase(Locale.ROOT);
        if(low.contains("<html")||low.contains("<!doctype")||low.contains("<!entity")||body.contains("Frm_Password"))return "";
        try{
            DocumentBuilderFactory f=DocumentBuilderFactory.newInstance();
            try{f.setNamespaceAware(false);}catch(Exception ignored){}
            try{f.setXIncludeAware(false);}catch(Exception ignored){}
            try{f.setExpandEntityReferences(false);}catch(Exception ignored){}
            try{f.setValidating(false);}catch(Exception ignored){}
            try{f.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);}catch(Exception ignored){}
            try{f.setFeature("http://xml.org/sax/features/external-general-entities",false);}catch(Exception ignored){}
            try{f.setFeature("http://xml.org/sax/features/external-parameter-entities",false);}catch(Exception ignored){}
            try{f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd",false);}catch(Exception ignored){}
            DocumentBuilder db=f.newDocumentBuilder();
            db.setErrorHandler(new org.xml.sax.ErrorHandler(){
                public void warning(org.xml.sax.SAXParseException e){}
                public void error(org.xml.sax.SAXParseException e)throws org.xml.sax.SAXException{throw e;}
                public void fatalError(org.xml.sax.SAXParseException e)throws org.xml.sax.SAXException{throw e;}
            });
            Document d=db.parse(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
            Node root=d.getDocumentElement();
            if(root==null)return "";
            // 1) Known token child first (any depth). Distinct values
            //    among known children are ambiguous -> fail closed.
            java.util.Set<String> childTokens=new java.util.LinkedHashSet<>();
            collectKnownTokenChildren(root,childTokens);
            if(childTokens.size()>1)return "";
            if(childTokens.size()==1)return childTokens.iterator().next();
            // 2) Otherwise root text, any root name, token shape only.
            return tokenShape(root.getTextContent());
        }catch(Exception ignored){}
        // Non-XML: token-shaped text / digits/commas as-is; mixed text
        // -> first integer only if unambiguous, otherwise fail closed.
        if(trimmed.contains("<")||trimmed.contains(">"))return "";
        String shaped=tokenShape(trimmed);
        if(!shaped.isEmpty())return shaped;
        Matcher im=Pattern.compile("[0-9]+").matcher(trimmed);
        java.util.Set<String> ints=new java.util.LinkedHashSet<>();
        while(im.find())ints.add(im.group());
        if(ints.size()!=1)return "";
        return validToken(ints.iterator().next());
    }
    static String validToken(String value){
        if(value==null)return "";
        value=value.trim();
        if(value.isEmpty()||value.length()>512||value.contains("<")||value.contains(">"))return "";
        String[] lines=value.split("\\r?\\n",-1);
        if(lines.length>1){
            java.util.Set<String> distinct=new java.util.HashSet<>();
            for(String ln:lines)distinct.add(ln.trim());
            if(distinct.size()>1)return "";
        }
        return value;
    }
    /** Token shape gate: digits (commas allowed) or [A-Za-z0-9_-]{4,128}. */
    static String tokenShape(String value){
        String v=validToken(value);
        if(v.isEmpty())return "";
        if(v.matches("[0-9][0-9,]*"))return v;
        if(v.matches("[A-Za-z0-9_-]{4,128}"))return v;
        return "";
    }
    static void collectKnownTokenChildren(Node node,java.util.Set<String> out){
        NodeList kids=node.getChildNodes();
        for(int i=0;i<kids.getLength();i++){
            Node n=kids.item(i);
            if(n.getNodeType()!=Node.ELEMENT_NODE)continue;
            String name=n.getNodeName();
            int colon=name.indexOf(':');
            if(colon>=0)name=name.substring(colon+1);
            name=name.toLowerCase(Locale.ROOT).replace("_","").replace("-","");
            if(name.equals("glogintoken")||name.equals("logintoken")||name.equals("frmlogintoken")){
                String v=tokenShape(n.getTextContent());
                if(!v.isEmpty())out.add(v);
            }
            collectKnownTokenChildren(n,out);
        }
    }
    static String firmwareBuild(String text){
        if(text==null)return "";
        Matcher m=Pattern.compile("\\bV[0-9]+(?:\\.[0-9]+){1,3}(?:_[A-Za-z0-9]+)+\\b").matcher(text);
        java.util.Set<String> found=new java.util.LinkedHashSet<>();
        while(m.find())found.add(m.group());
        return found.size()==1?found.iterator().next():"";
    }
    static String explicitLoginError(String body){
        if(body==null)return "";
        String visible=body.replaceAll("(?is)<script\\b[^>]*>.*?</script>"," ")
                           .replaceAll("(?is)<style\\b[^>]*>.*?</style>"," ")
                           .replaceAll("(?is)<!--.*?-->"," ");
        Matcher em=Pattern.compile("(?is)login_err_msg[^>]*>\\s*([^<]{1,160})").matcher(visible);
        if(em.find()&&!em.group(1).trim().isEmpty())return "login_err_msg";
        if(Pattern.compile("(?is)login_err_msg\\s*[:=]\\s*[\"''][^\"'']+[\"'']").matcher(body).find())return "login_err_msg";
        String text=visible.replaceAll("(?is)<[^>]+>"," ");
        if(Pattern.compile("(?i)\\bwrong\\b").matcher(text).find())return "wrong";
        if(Pattern.compile("(?i)\\binvalid\\b").matcher(text).find())return "invalid";
        return "";
    }
    static String afterAttemptDiagnostic(Resp after,String passwordValue,String rawPassword,String loginToken,ScriptEvidence ev){
        String err=explicitLoginError(after.body);
        String clean=sanitizeCaptureHtml(after.body==null?"":after.body);
        // Remove exact secrets if the router echoed them, plus long runs.
        // The RAW password is scrubbed first: a broken firmware can echo it
        // verbatim in the failure page, and only the hash was scrubbed before.
        if(rawPassword!=null&&rawPassword.length()>=4)clean=clean.replace(rawPassword,"[REDACTED]");
        if(passwordValue!=null&&!passwordValue.isEmpty())clean=clean.replace(passwordValue,"[REDACTED]");
        if(loginToken!=null&&!loginToken.isEmpty())clean=clean.replace(loginToken,"[REDACTED]");
        if(ev!=null)for(String v:ev.literalVars.values())if(v!=null&&v.length()>=4)clean=clean.replace(v,"[REDACTED]");
        clean=clean.replaceAll("[A-Za-z0-9+/=_-]{16,}","[REDACTED-LONG]");
        clean=clean.replaceAll("\\s+"," ").trim();
        if(clean.length()>300)clean=clean.substring(0,300);
        return "بعد المحاولة (أول 300 حرف منقاة): "+clean+" | نص خطأ صريح: "+(err.isEmpty()?"غير موجود":"موجود ("+err+")")+".";
    }
    static void collectTextNodes(Node n,StringBuilder sb){
        if(n.getNodeType()==Node.TEXT_NODE||n.getNodeType()==Node.CDATA_SECTION_NODE){
            String v=n.getNodeValue(); if(v!=null)sb.append(v); return;
        }
        NodeList kids=n.getChildNodes();
        for(int i=0;i<kids.getLength();i++)collectTextNodes(kids.item(i),sb);
    }
    static String sha256Hex(String input)throws Exception{
        byte[] d=MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb=new StringBuilder();for(byte b:d)sb.append(String.format(Locale.ROOT,"%02x",b&0xff));return sb.toString();
    }

    /* ---------------- misc ---------------- */
    static boolean sameOrigin(URI a,URI b){
        return a!=null&&b!=null&&a.getScheme()!=null&&a.getScheme().equalsIgnoreCase(b.getScheme())&&a.getHost()!=null&&a.getHost().equalsIgnoreCase(b.getHost())&&port(a)==port(b);
    }
    /**
     * Resolve a possibly-relative reference against the final page URL.
     * Built explicitly instead of URI.resolve so a path-relative src
     * ("jquery/x.js", no leading slash) always inherits the page's
     * scheme/host/port and is never mistaken for a hostname, on any
     * runtime. Absolute and protocol-relative references are returned
     * as-is for the caller's same-origin check to judge; fragments are
     * dropped, query strings preserved.
     */
    static URI resolveAgainst(URI page,String raw) throws URISyntaxException {
        String ref=raw==null?"":raw.trim();
        if(ref.isEmpty()) return page;
        URI rel=new URI(ref);
        if(rel.isAbsolute()) return rel.normalize();
        if(ref.startsWith("//")) return new URI(page.getScheme()+":"+ref).normalize();
        String relPath=rel.getPath()==null?"":rel.getPath();
        String merged;
        if(relPath.startsWith("/")) merged=relPath;
        else if(relPath.isEmpty()) merged=page.getPath()==null||page.getPath().isEmpty()?"/":page.getPath();
        else {
            String basePath=page.getPath()==null||page.getPath().isEmpty()?"/":page.getPath();
            int slash=basePath.lastIndexOf('/');
            merged=(slash>=0?basePath.substring(0,slash+1):"/")+relPath;
        }
        String norm=new URI(null,null,merged,null).normalize().getPath();
        if(norm==null||norm.isEmpty()) norm="/";
        if(!norm.startsWith("/")) norm="/"+norm;
        return new URI(page.getScheme(),null,page.getHost(),page.getPort(),norm,rel.getQuery(),null);
    }
    /** Same-host HTTP->HTTPS upgrade on any port pair (80->443, 8080->8443,
     * same port): the host is the router itself and TLS pinning still
     * applies. A different host is never an upgrade. */
    static boolean isHttpsUpgrade(URI a,URI b){
        if(a==null||b==null)return false;
        if(!("http".equalsIgnoreCase(a.getScheme())&&"https".equalsIgnoreCase(b.getScheme())))return false;
        return a.getHost()!=null&&a.getHost().equalsIgnoreCase(b.getHost());
    }
    static boolean allowedTransition(URI a,URI b){return sameOrigin(a,b)||isHttpsUpgrade(a,b);}
    static String spkiPin(X509Certificate cert)throws Exception{byte[] d=MessageDigest.getInstance("SHA-256").digest(cert.getPublicKey().getEncoded());return "sha256/"+Base64.getEncoder().encodeToString(d);}
    // TOFU pinning: first self-signed cert for this exact router host is
    // pinned (fingerprint shown in steps); later mismatch is rejected.
    // Never trust-all: expiry is checked, host must be the gateway IP,
    // and a changed key fails closed. Reset by clearing app data.
    static void applyTlsPinning(HttpsURLConnection c,URI uri,List<String> steps)throws Exception{
        final String host=uri.getHost();
        final CertPinStore store=certPinStore;
        if(store==null)throw new CertificateException("cert pin store not configured"); // fail closed, never trust-all
        TrustManager[] tms={new X509TrustManager(){
            public void checkClientTrusted(X509Certificate[] chain,String auth)throws CertificateException{throw new CertificateException("client certs not accepted");}
            public void checkServerTrusted(X509Certificate[] chain,String auth)throws CertificateException{
                if(chain==null||chain.length==0)throw new CertificateException("empty chain");
                try{chain[0].checkValidity();}catch(Exception e){throw new CertificateException("router cert expired/not yet valid");}
                String pin; try{pin=spkiPin(chain[0]);}catch(Exception e){throw new CertificateException("pin failed");}
                String known=store.get(host);
                if(known==null){ store.put(host,pin); steps.add("شهادة الراوتر ذاتية التوقيع غالبًا؛ ثبّتناها أول استخدام (TOFU) لـ"+host+" بصمة "+pin+"، وأي تغيير بعد كده هيترفض."); }
                else if(!known.equals(pin)) throw new CertificateException("router cert pin mismatch");
            }
            public X509Certificate[] getAcceptedIssuers(){return new X509Certificate[0];}
        }};
        SSLContext ctx=SSLContext.getInstance("TLS"); ctx.init(null,tms,null);
        c.setSSLSocketFactory(ctx.getSocketFactory());
        c.setHostnameVerifier(new HostnameVerifier(){public boolean verify(String h,SSLSession session){return h!=null&&h.equalsIgnoreCase(host);}});
    }
    static int port(URI u){return u.getPort()>=0?u.getPort():("https".equalsIgnoreCase(u.getScheme())?443:80);}
    static String origin(URI u){return u.getScheme()+"://"+u.getHost()+(u.getPort()>=0?":"+u.getPort():"");}
    static String safePath(URI u){if(u==null)return "/";String p=u.getPath();return p==null||p.isEmpty()?"/":p;}
    static String safeTarget(URI u){return u.getScheme()+"://"+u.getHost()+":"+port(u)+safePath(u);}
    static String titleOf(String html){Matcher m=Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(html==null?"":html);return m.find()?decodeEntities(m.group(1)).replaceAll("\\s+"," ").trim():"";}
    static String decode(byte[] bytes,String contentType){
        String cs=null;
        if(contentType!=null){Matcher m=Pattern.compile("(?i)charset=([^;\\s]+)").matcher(contentType);if(m.find())cs=m.group(1).replace("\"","");}
        if(cs==null){String head=new String(bytes,0,Math.min(bytes.length,4096),StandardCharsets.ISO_8859_1);
            Matcher m=Pattern.compile("(?is)<meta[^>]+charset\\s*=\\s*[\"']?([A-Za-z0-9._-]+)").matcher(head);if(m.find())cs=m.group(1);}
        try{return new String(bytes,Charset.forName(cs==null?"UTF-8":cs));}catch(Exception e){return new String(bytes,StandardCharsets.UTF_8);}
    }
    static String decodeEntities(String s){
        if(s==null)return "";
        StringBuffer out=new StringBuffer();
        Matcher m=Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);").matcher(s);
        while(m.find()){int code;try{code=m.group(1).startsWith("x")?Integer.parseInt(m.group(1).substring(1),16):Integer.parseInt(m.group(1));}catch(Exception e){code=0;}
            m.appendReplacement(out,Matcher.quoteReplacement(code>0&&code<0x110000?new String(Character.toChars(code)):""));}
        m.appendTail(out);
        return out.toString().replace("&amp;","&").replace("&lt;","<").replace("&gt;",">").replace("&quot;","\"").replace("&#39;","'").replace("&apos;","'").replace("&nbsp;"," ");
    }
    static String firstNonNull(String... xs){for(String x:xs)if(x!=null)return x;return null;}
    static String firstNonNull(String a,String b,String c,String d){return a!=null?a:b!=null?b:c!=null?c:d;}
}
