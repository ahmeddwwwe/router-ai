package com.ahmed.routerai;

import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.security.MessageDigest;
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
        Result(String v, List<String> s, String d) { verdict=v; steps=s; detail=d; }
    }
    static final long COOLDOWN_MS = 30000L; // safety pause, not a protocol claim
    static final long TOTAL_DEADLINE_MS = 25000L;
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);
    private static volatile long lastPostAtMs = 0L;
    static void steps0(Listener l){}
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
    public static Result connect(String ip, String user, String pass, Listener listener) {
        String host = ip == null ? "" : ip.trim();
        if(isPrivateIpv4(host)&&!CLEARTEXT_GATEWAYS.contains(host)){steps0(listener);List<String> st=new ArrayList<>();st.add("العنوان المحلي ده خارج قائمة بوابات HTTP المسموحة في التطبيق.");return new Result("rejected",st,"مش هنفتح HTTP لعناوين عشوائية. استخدم عنوان بوابة الواي فاي المكتشف أو أضفه بعد مراجعة أمنية.");}
        List<String> steps = new ArrayList<>();
        if (!isPrivateIpv4(host)) {
            steps.add("رفضنا العنوان: الربط الحقيقي لعناوين الشبكة المحلية فقط.");
            return new Result("rejected", steps, "اكتب عنوانًا محليًا مثل 192.168.1.1 وتأكد أن الهاتف على واي فاي البيت، لا بيانات الهاتف أو VPN.");
        }
        try { return connectTo(new URI("http://" + host + "/"), user, pass, listener, false); }
        catch (Exception e) { steps.add("تعذر بدء المحاولة."); return new Result("error", steps, "ما اتبعتش أي بيانات."); }
    }

    interface Transport { Resp execute(String method, URI uri, byte[] body, URI referer, boolean xhr, CookieJar jar, Session session) throws Exception; }
    static Result connectTo(URI base, String user, String pass, Listener listener, boolean testLoopback) {
        return connectTo(base,user,pass,listener,null);
    }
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
        final URI base; final String user; final String pass; final Listener listener; final List<String> steps;
        final CookieJar jar=new CookieJar(); final long deadline=System.nanoTime()+TOTAL_DEADLINE_MS*1000000L;
        final Transport transport; boolean postSubmitted=false;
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
            InputStream in=r.code>=400?c.getErrorStream():c.getInputStream();
            if(in!=null){
                ByteArrayOutputStream bos=new ByteArrayOutputStream(); byte[] buf=new byte[8192]; int n;
                while((n=in.read(buf))>0){ timeout(1); if(bos.size()+n>1048576){r.truncated=true;break;} bos.write(buf,0,n); }
                in.close(); r.body=decode(bos.toByteArray(),r.contentType);
            }
            c.disconnect(); return r;
        }
        Resp request(String method, URI uri, byte[] body, URI referer, boolean xhr) throws Exception {
            Resp r=raw(method,uri,body,referer,xhr);
            for(int hop=0;hop<6;hop++){
                if(!(r.code==301||r.code==302||r.code==303||r.code==307||r.code==308)) return r;
                if(r.location==null||r.location.trim().isEmpty()) return r;
                URI next=uri.resolve(r.location.trim());
                if(!sameOrigin(base,next)) throw new SecurityException("redirect leaves router origin");
                if((r.code==307||r.code==308)&&"POST".equals(method)) return r; // never resend credentials/body on redirect
                String m=method; byte[] b=body;
                if(r.code==303 || ((r.code==301||r.code==302)&&"POST".equals(method))){m="GET";b=null;}
                uri=next; r=raw(m,uri,b,referer,xhr);
            }
            throw new IOException("too many redirects");
        }
        Result run() {
            try {
                stage("reachability","بنحاول نوصل لصفحة الراوتر على "+base.getHost()+" …");
                Resp page=request("GET",base,null,null,false);
                String title=titleOf(page.body);
                stage("fetch-form","الراوتر رد (HTTP "+page.code+")"+(title.isEmpty()?"":" — "+title)+".");
                steps.add(diagnostics(page,null));
                if(page.truncated) return done("unknown-form","صفحة الدخول أكبر من حد القراءة الآمن، فما بعتنا أي بيانات.");
                Form form=chooseForm(page.body);
                if(form==null) return done("no-login-form","وصلنا لجهاز، لكن ما لقيناش نموذج دخول معروف، فما بعتنا أي بيانات. تأكد من المتصفح أن العنوان ده راوترك.");
                String scripts=fetchScripts(page);
                if(scripts==null) return done("unknown-form","سكريبتات صفحة الدخول غير مكتملة القراءة (عدد أو حجم أو رد غير ناجح)، فالأدلة ناقصة وما بعتنا أي بيانات بدل التخمين.");
                ScriptEvidence ev=analyzeScripts(scripts,form);
                steps.add("أدلة السكريبتات: "+ev.summary()+".");
                if(user==null||user.isEmpty()||pass==null||pass.isEmpty())
                    return done("need-credentials","لقينا صفحة الدخول. اكتب اسم مستخدم وكلمة مرور إعدادات الراوتر من الملصق — مش كلمة مرور الواي فاي.");
                if(!"POST".equals(form.method)) return done("unknown-form","نموذج الدخول مش POST، فرفضنا إرسال كلمة المرور في رابط GET أو بطريقة غير مثبتة.");
                boolean frm=form.has("Frm_Username")&&form.has("Frm_Password");
                String passwordValue=pass;
                if(true) { // no plaintext/unknown-form submission: every login needs script-proven transform
                    if(!frm) return done("unknown-form","صفحة الدخول مش نموذج V3.5 المثبت، فما بعتنا كلمة مرور صريحة لصفحة مجهولة.");
                    if(ev.tokenEndpoint==null) return done("unknown-form","نموذج V3.5 موجود، لكن سكريبتات الصفحة ما أثبتتش مسار توكن الدخول، فما بعتنا أي بيانات بدل التخمين.");
                    if(ev.formula==null) return done("unknown-form","لقينا مسار التوكن، لكن سكريبتات الصفحة ما أثبتتش صيغة تحويل كلمة المرور أو حالة أحرف الهاش، فما بعتنا أي بيانات. دي حالة تحتاج التقاط طلب متصفح ناجح منقّى من الأسرار.");
                    URI tokUri=page.uri.resolve(ev.tokenEndpoint);
                    if(!sameOrigin(base,tokUri)) return done("rejected","مسار التوكن بيخرج بره الراوتر، فرفضنا الطلب.");
                    stage("extract-token","بنطلب توكن الدخول من الراوتر نفسه …");
                    Resp tok=request("GET",tokUri,null,page.uri,true);
                    String token=parseXmlToken(tok.body);
                    steps.add("رد التوكن: HTTP "+tok.code+"، بنية XML "+(token.isEmpty()?"غير مثبتة":"مثبتة")+".");
                    if(token.isEmpty()) return done("unknown-form","رد التوكن ما كانش XML بعنصر توكن واضح، فاعتبرناه غير مثبت وما بعتنا أي بيانات.");
                    passwordValue=ev.formula.apply(pass,token);
                    stage("submit-login","أثبتنا صيغة التحويل من سكريبت الصفحة، وهنبعت نموذج الراوتر الفعلي مرة واحدة بس …");
                }
                List<Field> fields=buildFields(form,ev,passwordValue);
                if(fields==null) return done("unknown-form","ما قدرناش نثبت قيم حقول الدخول من الصفحة والسكريبتات، فما بعتنا أي بيانات.");
                URI action=resolveAction(page.uri,form.action);
                if(!sameOrigin(base,action)) return done("rejected","نموذج الدخول بيبعت لعنوان مختلف عن الراوتر، فرفضنا الإرسال حماية لبياناتك.");
                steps.add("الإرسال: "+form.method+" "+safePath(action)+"، الحقول (أسماء وأنواع فقط): "+fieldSummary(fields)+".");
                byte[] body=formEncode(fields).getBytes(StandardCharsets.UTF_8);
                lastPostAtMs=System.currentTimeMillis(); postSubmitted=true;
                Resp after=request(form.method,action,"GET".equals(form.method)?null:body,page.uri,false);
                stage("verify-session","الراوتر رد بعد الدخول (HTTP "+after.code+")، وبنتحقق من الجلسة …");
                steps.add(diagnostics(after,null));
                Result v=verdict(after);
                if(v.verdict.equals("unknown-session")){
                    try{ Resp root=request("GET",base,null,after.uri,false); Result rv=verdict(root); if(rv.verdict.equals("login-ok")||rv.verdict.equals("login-failed")) return rv; }catch(Exception ignored){}
                }
                return v;
            } catch(SocketTimeoutException e){
                if(postSubmitted) return done("unknown-session","انتهت المهلة بعد إرسال الدخول، فالنتيجة مجهولة وقد يكون الراوتر استلم المحاولة. ما تكررش بسرعة؛ استنى فترة الحماية وجرّب المتصفح.");
                return done("unreachable","الراوتر ما ردش في الوقت المحدد. تأكد إنك على واي فاي البيت وقريب منه، واقفل بيانات الهاتف وVPN مؤقتًا.");
            } catch(SecurityException e){
                if(postSubmitted) return done("unknown-session","الراوتر استلم إرسال الدخول ثم طلب تحويلًا لعنوان خارجي، فما تابعناش التحويل والنتيجة مجهولة. ما تكررش بسرعة؛ استنى فترة الحماية وجرّب المتصفح.");
                return done("rejected","رفضنا خطوة كانت هتخرج بره عنوان الراوتر نفسه، وما بعتنا بيانات دخول لجهة تانية.");
            } catch(Exception e){
                if(postSubmitted) return done("unknown-session","حصل خطأ بعد إرسال الدخول، فالنتيجة مجهولة وقد يكون الراوتر استلم المحاولة. ما تكررش بسرعة.");
                steps.add("حصل خطأ أثناء المحاولة ("+e.getClass().getSimpleName()+").");
                return done("error","ما غيّرنا أي إعداد. تأكد من واي فاي البيت وعنوان الراوتر، واستنى دقيقة قبل محاولة جديدة.");
            }
        }
        Result done(String v,String d){ return new Result(v,steps,d); }
        Result verdict(Resp after){
            Form f=chooseForm(after.body);
            boolean loginAgain=f!=null && f.hasPassword();
            String low=after.body.toLowerCase(Locale.ROOT);
            // Word boundaries: "want"/"unwanted" must not count as WAN, and
            // scattered substrings are not session proof. Require a logout
            // word plus two distinct structural words (DSL/WAN/WLAN).
            boolean logoutWord=Pattern.compile("\\blogout\\b").matcher(low).find()||after.body.contains("تسجيل الخروج");
            int structural=0;
            for(String w:new String[]{"dsl","wan","wlan"}) if(Pattern.compile("\\b"+w+"\\b").matcher(low).find()) structural++;
            boolean marker=logoutWord&&structural>=2;
            if(after.code==401||after.code==403) return done("login-failed","الراوتر رفض الدخول (HTTP "+after.code+"). استنى قبل محاولة جديدة وراجع بيانات الملصق.");
            if(after.code<200||after.code>=400) return done("unknown-session","رد الراوتر HTTP "+after.code+" لا يثبت نجاح الدخول، فمش هنقول نجح.");
            if(!loginAgain && marker) return done("login-ok","الدخول نجح: اختفى نموذج الدخول وظهرت علامة جلسة داخلية. دي قراءة حالة بس وما غيّرنا أي إعداد.");
            if(loginAgain) return done("login-failed","لسه نموذج الدخول ظاهر، فالدخول ما نجحش. ممكن البيانات أو صيغة الفيرموير مختلفة، أو الدخول مقفول مؤقتًا. استنى دقيقة، وراجع بيانات إعدادات الراوتر من الملصق — مش باسورد الواي فاي — وجرّب المتصفح للتأكد.");
            return done("unknown-session","اختفى نموذج الدخول لكن ما لقيناش علامة جلسة داخلية مؤكدة، فمش هنقول نجح. ابعت التشخيص الآمن ده للمراجعة.");
        }
        String fetchScripts(Resp page){
            StringBuilder all=new StringBuilder();
            Matcher inline=Pattern.compile("(?is)<script\\b([^>]*)>(.*?)</script>").matcher(page.body);
            List<String> names=new ArrayList<>();
            while(inline.find()){ if(!inline.group(1).toLowerCase(Locale.ROOT).contains("src=")) all.append('\n').append(inline.group(2)); }
            Matcher src=Pattern.compile("(?is)<script\\b[^>]*\\bsrc\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").matcher(page.body);
            int count=0;
            while(src.find()){
                count++;
                if(count>12) return null; // more scripts than we can prove: fail closed, never silently skip evidence
                String s=firstNonNull(src.group(1),src.group(2),src.group(3)); if(s==null||s.trim().isEmpty())return null;
                URI u=page.uri.resolve(decodeEntities(s.trim()));
                if(!sameOrigin(base,u)) return null; // external script could hold/conflict with the contract
                String name=safePath(u); name=name.substring(name.lastIndexOf('/')+1); if(!name.isEmpty())names.add(name);
                try{ Resp r=request("GET",u,null,page.uri,false);
                    if(r.code<200||r.code>=300||r.truncated) return null;
                    all.append('\n').append(r.body);
                }catch(Exception e){ return null; }
            }
            if(!names.isEmpty()) steps.add("سكريبتات خارجية (أسماء فقط): "+String.join("، ",names)+".");
            return all.toString();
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
                if(f.name.equals("Frm_Username")&&!f.type.equals("hidden")){v=user;userDone=true;}
                // Hidden fields whose name merely contains "user" keep their
                // page value; username is never sprayed into unknown fields.
                else if(f.name.equals("FakePasPassword")){
                    if(ev.fakeValue==null) return null;
                    if(ev.fakeValue.equals("__PASSWORD__")) return null; v=ev.fakeValue.equals("__HASH__")?passwordValue:ev.fakeValue;
                }
                else if(f.name.equals("Frm_Password")||f.type.equals("password")||f.name.equalsIgnoreCase("Password")){v=passwordValue;passDone=true;}
                else if(ev.assignments.containsKey(f.name) && f.value.isEmpty() && !f.type.equals("hidden")) v=ev.assignments.get(f.name); // script never overrides a real hidden value
                out.add(f.copy(v));
            }
            // Script-added fields only when a literal assignment proves them.
            for(String name:Arrays.asList("action","frashnum","Frm_Logintoken","_sessionToken")){
                if(ev.assignments.containsKey(name)&&!hasField(out,name))
                    out.add(new Field(name,ev.assignments.get(name),"hidden",false,false));
            }
            return userDone&&passDone?out:null;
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
        return page.resolve(decodeEntities(action.trim()));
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
        final boolean tokenFirst,upper;
        Formula(boolean t,boolean u){tokenFirst=t;upper=u;}
        String apply(String pass,String token)throws Exception{String h=sha256Hex(tokenFirst?token+pass:pass+token);return upper?h.toUpperCase(Locale.ROOT):h;}
        public String toString(){return "SHA256("+(tokenFirst?"token+password":"password+token")+") hex "+(upper?"upper":"lower");}
    }
    static final class ScriptEvidence{
        String tokenEndpoint; Formula formula; String fakeValue;
        final Map<String,String> assignments=new LinkedHashMap<>();
        String summary(){return "مسار توكن "+(tokenEndpoint==null?"غير مثبت":"مثبت")+"، صيغة "+(formula==null?"غير مثبتة":formula)+
            "، FakePasPassword "+(fakeValue==null?"غير مثبتة":"مثبتة من السكريبت")+"، حقول سكريبت مثبتة "+assignments.keySet();}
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
        for(String name:Arrays.asList("action","frashnum","Frm_Logintoken","_sessionToken","IF_LogOff","_LuQUID_AccessDeviceRadio")){
            Set<String> vals=new LinkedHashSet<>();
            Matcher m=Pattern.compile("(?is)(?:\\$\\(\\s*[\"']#?"+Pattern.quote(name)+"[\"']\\s*\\)\\s*\\.val\\(\\s*[\"']([^\"']*)[\"']\\s*\\)|(?:getElementById\\(\\s*[\"']"+Pattern.quote(name)+"[\"']\\s*\\)|(?:document\\.[A-Za-z_$][\\w$]*\\.)?"+Pattern.quote(name)+")\\s*\\.value\\s*=(?!=)\\s*[\"']([^\"']*)[\"'])").matcher(s);
            while(m.find())vals.add(m.group(1)!=null?m.group(1):m.group(2));
            if(vals.size()==1)ev.assignments.put(name,vals.iterator().next());
        }
        if(form!=null&&form.has("action"))ev.assignments.remove("action");
        // FakePasPassword proof: same strict adjacency; collect all, conflict=null.
        Set<String> fakes=new LinkedHashSet<>();
        Matcher fake=Pattern.compile("(?is)(?:\\$\\(\\s*[\"']#?FakePasPassword[\"']\\s*\\)\\s*\\.val\\(\\s*([^)]*?)\\)|(?:getElementById\\(\\s*[\"']FakePasPassword[\"']\\s*\\)|(?:document\\.[A-Za-z_$][\\w$]*\\.)?FakePasPassword)\\s*\\.value\\s*=(?!=)\\s*([^;]+))").matcher(s);
        while(fake.find()){
            String rhs=(fake.group(1)!=null?fake.group(1):fake.group(2)).trim();
            if(rhs.isEmpty()||rhs.startsWith("="))continue; // .val() getter / == comparison is not assignment
            if(rhs.matches("[\"']\\s*[\"']"))fakes.add("");
            else if(rhs.matches("[\"'][*•]+[\"']"))fakes.add(rhs.substring(1,rhs.length()-1));
            else if(rhs.toLowerCase(Locale.ROOT).contains("sha256"))fakes.add("__HASH__");
            else if(rhs.toLowerCase(Locale.ROOT).contains("pass"))fakes.add("__PASSWORD__");
            else fakes.add("__UNKNOWN__");
        }
        if(fakes.size()==1&&!fakes.contains("__UNKNOWN__"))ev.fakeValue=fakes.iterator().next();
        // Formula proof: sha256(a+b) with explicit hex case; conflicts=null.
        Set<String> formulas=new LinkedHashSet<>(); Formula found=null;
        Matcher sha=Pattern.compile("(?is)sha256\\s*\\(\\s*([^()]+?\\+[^()]+?)\\)\\s*(\\.toUpperCase\\s*\\(\\s*\\))?\\s*(\\.toLowerCase\\s*\\(\\s*\\))?").matcher(s);
        while(sha.find()){
            String[] parts=sha.group(1).split("\\+");
            if(parts.length!=2)continue;
            String a=parts[0].toLowerCase(Locale.ROOT),b=parts[1].toLowerCase(Locale.ROOT);
            boolean aPass=a.contains("pass")||a.contains("pwd"),bPass=b.contains("pass")||b.contains("pwd");
            boolean aTok=a.contains("token")||a.contains("xml"),bTok=b.contains("token")||b.contains("xml");
            if(!((aPass&&bTok)||(aTok&&bPass)))continue;
            Boolean upper=null;
            if(sha.group(2)!=null)upper=true; else if(sha.group(3)!=null)upper=false;
            if(upper==null){formulas.add("nocase");continue;}
            Formula f=new Formula(aTok,upper); formulas.add(f.toString()); found=f;
        }
        if(formulas.size()==1&&found!=null)ev.formula=found;
        return ev;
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
    static String parseXmlToken(String body){
        if(body==null||body.toLowerCase(Locale.ROOT).contains("<html")||body.toLowerCase(Locale.ROOT).contains("<!doctype")||body.contains("Frm_Password"))return "";
        try{
            DocumentBuilderFactory f=DocumentBuilderFactory.newInstance();
            try{f.setNamespaceAware(false);}catch(Exception ignored){}
            try{f.setXIncludeAware(false);}catch(Exception ignored){} // some Android parsers reject this; DOCTYPE already rejected above
            try{f.setExpandEntityReferences(false);}catch(Exception ignored){}
            try{f.setFeature("http://xml.org/sax/features/external-general-entities",false);}catch(Exception ignored){}
            try{f.setFeature("http://xml.org/sax/features/external-parameter-entities",false);}catch(Exception ignored){}
            try{f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd",false);}catch(Exception ignored){}
            Document d=f.newDocumentBuilder().parse(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
            NodeList all=d.getElementsByTagName("*");
            for(int i=0;i<all.getLength();i++){
                Element e=(Element)all.item(i); String n=e.getTagName().toLowerCase(Locale.ROOT);
                if(n.equals("g_logintoken")||n.equals("logintoken")||n.equals("frm_logintoken")){
                    String v=e.getTextContent()==null?"":e.getTextContent().trim();
                    if(v.matches("[A-Za-z0-9_-]{4,128}"))return v;
                }
            }
        }catch(Exception ignored){}
        return "";
    }
    static String sha256Hex(String input)throws Exception{
        byte[] d=MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb=new StringBuilder();for(byte b:d)sb.append(String.format(Locale.ROOT,"%02x",b&0xff));return sb.toString();
    }

    /* ---------------- misc ---------------- */
    static boolean sameOrigin(URI a,URI b){
        return a.getScheme().equalsIgnoreCase(b.getScheme())&&a.getHost()!=null&&a.getHost().equalsIgnoreCase(b.getHost())&&port(a)==port(b);
    }
    static int port(URI u){return u.getPort()>=0?u.getPort():("https".equalsIgnoreCase(u.getScheme())?443:80);}
    static String origin(URI u){return u.getScheme()+"://"+u.getHost()+(u.getPort()>=0?":"+u.getPort():"");}
    static String safePath(URI u){String p=u.getPath();return p==null||p.isEmpty()?"/":p;}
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
