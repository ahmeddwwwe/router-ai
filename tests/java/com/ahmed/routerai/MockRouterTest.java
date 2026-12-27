package com.ahmed.routerai;
import java.net.*; import java.nio.charset.StandardCharsets; import java.util.*;
/** In-memory mock router. Sandbox blocks Java direct TCP, so this injects a
 * transport into the exact production RouterCore logic (redirects, cookies,
 * form parsing, token XML, hashing, verdict, cooldown). Socket layer itself
 * remains to be proven on Ahmed's phone. */
public class MockRouterTest {
    static int passed=0,failed=0; static List<String> failures=new ArrayList<>();
    static void check(String n,boolean ok){if(ok)passed++;else{failed++;failures.add(n);System.out.println("FAIL "+n);}}
    static RouterCore.Resp resp(int code,String body,String... h){
        RouterCore.Resp r=new RouterCore.Resp();r.code=code;r.body=body;
        for(int i=0;i+1<h.length;i+=2){if(h[i].equals("Location"))r.location=h[i+1];if(h[i].equals("Set-Cookie"))r.setCookies.add(h[i+1]);if(h[i].equals("Content-Type"))r.contentType=h[i+1];}
        return r;
    }
    static Map<String,List<String>> form(byte[] body)throws Exception{
        Map<String,List<String>> m=new LinkedHashMap<>(); if(body==null)return m;
        for(String p:new String(body,StandardCharsets.UTF_8).split("&")){int i=p.indexOf('=');String k=URLDecoder.decode(i<0?p:p.substring(0,i),"UTF-8");String v=i<0?"":URLDecoder.decode(p.substring(i+1),"UTF-8");m.computeIfAbsent(k,x->new ArrayList<>()).add(v);}
        return m;
    }
    /** Fixture files are required evidence: missing = loud failure, no skip. */
    static String readFixture(String path)throws Exception{
        java.nio.file.Path fp=java.nio.file.Path.of(path);
        if(!java.nio.file.Files.isRegularFile(fp))
            throw new IllegalStateException("FIXTURE MISSING (fail, not skip): "
                +fp.toAbsolutePath()+" — restore tests/fixtures from the repo");
        return java.nio.file.Files.readString(fp);
    }
    public static void main(String[] args)throws Exception{
        final byte[][] posted={null}; final String[] cookieSeen={""}; final String[] referer={""};
        RouterCore.Transport a=(method,uri,body,ref,xhr,jar,session)->{
            String path=uri.getPath();
            if(path.equals("/"))return resp(302,"","Location","/login/page.ghtml?x=secret","Set-Cookie","SID=one; Path=/");
            if(path.equals("/login/page.ghtml")){
                String html="<html><head><title>ZXHN H168N V3.5</title><script src='../js/login.js'></script>"
                +"<script>var g_loginToken='';function go(){var Password=document.getElementById('FakePasPassword').value;"
                +"document.getElementById('Frm_Password').value=sha256(Password+g_loginToken).toLowerCase();"
                +"document.getElementById('FakePasPassword').value='';}</script></head><body>"
                +"<form method='post' action='submit.ghtml?from=login#frag'>"
                +"<input type='hidden' name='IF_LogOff' value='0'><input type='hidden' name='_LuQUID_AccessDeviceRadio' value='1'>"
                +"<input name='Frm_Username'><input type='password' name='FakePasPassword'>"
                +"<input type='hidden' name='Frm_Password'><input type='hidden' name='action' value='login'>"
                +"<input type='hidden' name='frashnum' value='7'><input type='hidden' name='Frm_Logintoken' value='abc'>"
                +"<input type='hidden' name='_sessionToken' value='sess123456'>"
                +"<input type='checkbox' name='remember' value='yes' checked><input type='checkbox' name='off' value='yes'>"
                +"<input name='disabledField' value='x' disabled><select name='lang'><option value='en'>EN</option><option value='ar' selected>AR</option></select>"
                +"<textarea name='note'>a&amp;b</textarea><input type='submit' name='loginBtn' value='Login'></form></body></html>";
                return resp(200,html,"Content-Type","text/html; charset=UTF-8","Set-Cookie","SID=two; Path=/");
            }
            if(path.equals("/js/login.js"))return resp(200,"var u='/function_module/login_module/login_page/logintoken_lua.lua';var hex='0123456789abcdef';");
            if(path.equals("/function_module/login_module/login_page/logintoken_lua.lua")){
                cookieSeen[0]=jar.header(uri); return resp(302,"","Location","/token.xml","Set-Cookie","TOK=bound; Path=/");
            }
            if(path.equals("/token.xml"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>","Content-Type","text/xml");
            if(path.equals("/login/submit.ghtml")&&"POST".equals(method)){posted[0]=body;referer[0]=String.valueOf(ref);return resp(302,"","Location","/start.ghtml");}
            if(path.equals("/login/submit.ghtml"))return resp(404,"no");
            if(path.equals("/start.ghtml"))return resp(200,"<html><body><a>Logout</a> DSL WAN</body></html>");
            return resp(404,"no");
        };
        RouterCore.resetGuardForTest();
        RouterCore.Result r=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","p@ss word",null,a);
        check("A verdict login-ok",r.verdict.equals("login-ok"));
        Map<String,List<String>> f=form(posted[0]);
        // Proven on the device (2026-12-27): the router reads the POST names
        // Username/Password, not the page's input names Frm_Username/Frm_Password.
        check("A POST Username",f.getOrDefault("Username",List.of()).equals(List.of("admin")));
        check("A POST hash pass+token lower",f.getOrDefault("Password",List.of()).equals(List.of(RouterCore.sha256Hex("p@ss word"+"tok12345"))));
        check("A page input names not sent",!f.containsKey("Frm_Username")&&!f.containsKey("Frm_Password"));
        check("A decoy FakePasPassword never sent",!f.containsKey("FakePasPassword"));
        check("A preserved action/frashnum/Frm_Logintoken/_sessionToken",f.containsKey("action")&&f.containsKey("frashnum")&&f.containsKey("Frm_Logintoken")&&f.containsKey("_sessionToken"));
        check("A checkbox/select/textarea/submit",f.containsKey("remember")&&!f.containsKey("off")&&f.getOrDefault("lang",List.of()).equals(List.of("ar"))&&f.getOrDefault("note",List.of()).equals(List.of("a&b"))&&f.containsKey("loginBtn"));
        check("A disabled omitted",!f.containsKey("disabledField"));
        check("A cookie replaced SID=two",cookieSeen[0].contains("SID=two")&&!cookieSeen[0].contains("SID=one"));
        check("A referer final page",referer[0].contains("/login/page.ghtml"));
        check("A diagnostics no query/token/password",r.steps.stream().noneMatch(x->x.contains("x=secret")||x.contains("tok12345")||x.contains("p@ss")));
        check("A cooldown after POST",RouterCore.cooldownRemainingMs()>0);
        check("A cooldown verdict",RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","x",null,a).verdict.equals("cooldown"));

        final boolean[] bPosted={false};
        RouterCore.Transport b=(method,uri,body,ref,xhr,jar,session)->{
            String p=uri.getPath();
            if(p.equals("/"))return resp(200,"<script>var u='/x/logintoken_lua.lua';var h='0123456789abcdef';function go(){var Password=1;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
            if(p.equals("/x/logintoken_lua.lua"))return resp(302,"<html>12345678</html>","Location","/login");
            if(p.equals("/login"))return resp(200,"<html><form><input type='password' name='Frm_Password'></form>12345678</html>");
            if(p.equals("/go")){bPosted[0]=true;return resp(200,"Logout");}
            return resp(404,"");
        };
        RouterCore.resetGuardForTest();
        RouterCore.Result rb=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","secret",null,b);
        check("B fake token rejected no submit",rb.verdict.equals("unknown-form")&&!bPosted[0]);

        final byte[][] cPosted={null};
        RouterCore.Transport c=(method,uri,body,ref,xhr,jar,session)->{
            String p=uri.getPath();
            if(p.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(g_loginToken+Password).toUpperCase();FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
            if(p.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>ABC12345</ajax_response_xml_root>","Content-Type","text/xml");
            if(p.equals("/go")){cPosted[0]=body;return resp(200,"<html>Logout WAN DSL</html>");}
            return resp(404,"");
        };
        RouterCore.resetGuardForTest();
        RouterCore.Result rc=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,c);
        check("C token+pass upper",form(cPosted[0]).getOrDefault("Password",List.of()).equals(List.of(RouterCore.sha256Hex("ABC12345pw").toUpperCase(Locale.ROOT))));
        check("C login ok",rc.verdict.equals("login-ok"));

        // ---- Proven device contract, 2026-12-27 -------------------------------
        final String loginPage="<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;"
            +"Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script>"
            +"<form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'>"
            +"<input type='hidden' name='Frm_Password'></form>";
        // P1: the login token request carries the cache-busting ?_=<ms>.
        final String[] tokQuery={null};
        RouterCore.Transport cp1=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
            if(pp.equals("/"))return resp(200,loginPage);
            if(pp.equals("/t/logintoken_lua.lua")){tokQuery[0]=u.getRawQuery();return resp(302,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");}
            if(pp.equals("/go"))return resp(302,"","Location","/start");
            return resp(404,""); };
        RouterCore.resetGuardForTest(); RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,cp1);
        check("P1 token request carries _=timestamp",tokQuery[0]!=null&&tokQuery[0].matches("(^|.*&)_=\\d{10,}"));

        // P2: the POST's own 3xx is the login answer (it carries Set-Cookie);
        // the page it points to is opened once by GET, never re-POSTed.
        final boolean[] followed={false}; final String[] p2body={null}; final String[] p2afterMethod={null};
        RouterCore.Transport cp2=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
            if(pp.equals("/"))return resp(200,loginPage);
            if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
            if(pp.equals("/go")&&"POST".equals(m)){p2body[0]=new String(bb,StandardCharsets.UTF_8);
                return resp(302,"","Location","/after","Set-Cookie","SID="+"cd".repeat(32)+"; Path=/");}
            if(pp.equals("/after")){followed[0]=true;p2afterMethod[0]=m;return resp(200,"<html><body>IF_LogOff menu</body></html>");}
            return resp(404,""); };
        RouterCore.resetGuardForTest(); RouterCore.Result p2r=RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,cp2);
        check("P2 POST 3xx SID decides login-ok",p2r.verdict.equals("login-ok"));
        check("P2 post-login page opened by GET",followed[0]&&"GET".equals(p2afterMethod[0]));
        check("P2 POST body uses Username/Password",p2body[0]!=null&&p2body[0].contains("Username=a")&&p2body[0].contains("Password=")&&!p2body[0].contains("Frm_"));

        // P3: SID cookie means login-ok, even with an empty 302 body.
        final RouterCore.CookieJar[] p3jar={null};
        RouterCore.Transport cp3=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath(); p3jar[0]=jar;
            if(pp.equals("/"))return resp(200,loginPage);
            if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
            if(pp.equals("/go")&&"POST".equals(m))return resp(302,"","Set-Cookie","SID="+"ab".repeat(32)+"; Path=/");
            return resp(404,""); };
        RouterCore.resetGuardForTest(); RouterCore.Result p3r=RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,cp3);
        check("P3 SID cookie is login-ok",p3r.verdict.equals("login-ok")&&p3jar[0].names().contains("SID"));

        // P4: 302 without SID (wrong password) is never login-ok, whatever the body.
        RouterCore.Transport cp4=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
            if(pp.equals("/"))return resp(200,loginPage);
            if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
            if(pp.equals("/go")&&"POST".equals(m))return resp(302,"<html><body>Logout DSL WAN</body></html>","Location","/");
            return resp(404,""); };
        RouterCore.resetGuardForTest(); RouterCore.Result p4r=RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","wrong",null,cp4);
        check("P4 302 without SID is not login-ok",!p4r.verdict.equals("login-ok"));

        // ---- Full coverage: the router's own menu is the sitemap -----------
        final String homeMenu="<html><body>menu"
            + "<a href='/getpage.lua?pid=1002&nextpage=ManagDiag_arpTable_t.lp'>arp</a>"
            + "<a href='/getpage.lua?pid=1002&nextpage=Localnet_RouteIpv4_t.lp'>route</a>"
            + "<a href='/getpage.lua?pid=1002&nextpage=Internet_QoS_Basic_t.lp'>qos</a>"
            + "</body></html>";
        RouterCore.Transport cv=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
            String q=u.getRawQuery()==null?"":u.getRawQuery();
            if(pp.equals("/home.html"))return resp(200,homeMenu);
            if(pp.equals("/"))return resp(200,loginPage+homeMenu);
            if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
            if(pp.equals("/go")&&"POST".equals(m))return resp(302,"","Location","/home.html","Set-Cookie","SID="+"ef".repeat(32)+"; Path=/");
            if(pp.equals("/getpage.lua")){
                if(q.contains("ManagDiag_arpTable_t.lp"))return resp(302,"<html><script>var d='/common_page/ManagDiag_arpTable_lua.lua';</script></html>");
                if(q.contains("Localnet_RouteIpv4_t.lp"))return resp(302,"<html><script>var d='/common_page/Localnet_RouteTableIpv4_lua.lua';</script></html>");
                if(q.contains("Internet_QoS_Basic_t.lp"))return resp(302,"","Location","/");   // 302, no body
            }
            if(pp.equals("/common_page/ManagDiag_arpTable_lua.lua"))return resp(302,"<r><OBJ_GETARPINST_ID><Instance><ParaName>DestIP</ParaName><ParaValue>192.168.1.3</ParaValue></Instance><Instance><ParaName>DestIP</ParaName><ParaValue>192.168.1.2</ParaValue></Instance></OBJ_GETARPINST_ID></r>");
            if(pp.equals("/common_page/Localnet_RouteTableIpv4_lua.lua"))return resp(302,"<r><OBJ_ROUTETABLE_ID><Instance><ParaName>DestIP</ParaName><ParaValue>0.0.0.0</ParaValue><ParaName>GWIP</ParaName><ParaValue>41.47.224.1</ParaValue></Instance></OBJ_ROUTETABLE_ID></r>");
            return resp(404,"no");
        };
        RouterCore.resetGuardForTest(); RouterCore.Result cvr=RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,cv);
        String cj=cvr.postLoginJson==null?"":cvr.postLoginJson;
        check("coverage counts the router's own menu",cj.contains("\"menuTotal\":3"));
        check("coverage says which menu pages were read",cj.contains("\"menuRead\":2"));
        check("unread menu page carries its reason",cj.contains("Internet_QoS_Basic_t.lp")&&cj.contains("من غير جسم"));


        check("origin prefix trap",!RouterCore.sameOrigin(URI.create("http://192.168.1.1/"),URI.create("http://192.168.1.10/")));
        check("xml token structural",RouterCore.parseXmlToken("<ajax_response_xml_root>abc12345</ajax_response_xml_root>").equals("abc12345"));
        // Token = whole response text, as g_loginToken's $(xml).text() does
        // (Ahmed capture 2026-12-25: HTTP 200, no token element).
        check("TOK-a ajax root text",RouterCore.parseXmlToken("<ajax_response_xml_root>tokA123</ajax_response_xml_root>").equals("tokA123"));
        check("TOK-b root text is getTextContent",RouterCore.parseXmlToken("<ajax_response_xml_root>ab<a>XX</a>cd</ajax_response_xml_root>").equals("abXXcd"));
        check("TOK-c plain digits and mixed first integer",RouterCore.parseXmlToken(" 123,456 \n").equals("123,456")&&RouterCore.parseXmlToken("token: 98765").equals("98765")&&RouterCore.parseXmlToken("no digits").isEmpty()&&RouterCore.parseXmlToken("1 and 2").isEmpty());
        check("TOK-d empty body fail closed",RouterCore.parseXmlToken("").isEmpty()&&RouterCore.parseXmlToken("   ").isEmpty()&&RouterCore.parseXmlToken("<ajax_response_xml_root> </ajax_response_xml_root>").isEmpty());
        check("TOK-e body with angle bracket fail closed",RouterCore.parseXmlToken("abc<def").isEmpty()&&RouterCore.parseXmlToken("abc>def").isEmpty());
        check("TOK overlong fail closed",RouterCore.parseXmlToken("x".repeat(513)).isEmpty());
        check("TOK-f any root digits token",RouterCore.parseXmlToken("<root>987654</root>").equals("987654")&&RouterCore.parseXmlToken("<?xml version='1.0'?><root>987654</root>").equals("987654")&&RouterCore.parseXmlToken("<whatever>tok_123-ABC</whatever>").equals("tok_123-ABC"));
        check("TOK-g known token child first",RouterCore.parseXmlToken("<root><g_loginToken>tok12345</g_loginToken></root>").equals("tok12345")&&RouterCore.parseXmlToken("<root><logintoken>tok67890</logintoken></root>").equals("tok67890")&&RouterCore.parseXmlToken("<root>junk<g_logintoken>tok11111</g_logintoken></root>").equals("tok11111"));
        check("TOK two different lines fail closed",RouterCore.parseXmlToken("<ajax_response_xml_root>lineOne\nlineTwo</ajax_response_xml_root>").isEmpty());
        check("xml rejects html number",RouterCore.parseXmlToken("<html>12345678</html>").isEmpty());
        check("entities",RouterCore.decodeEntities("&#90;&#x58;&amp;").equals("ZX&"));
        check("form encoding space",RouterCore.urlEncode("a b+c").equals("a+b%2Bc"));

        // Negative: unknown/plain form, GET form, Fake plaintext, hex guess, 307 resend, weak success
        final boolean[] nPosted={false};
        RouterCore.Transport n1=(m,u,bb,ref,x,jar,sess)->{ if(u.getPath().equals("/go"))nPosted[0]=true; return resp(200,"<form method='post' action='/go'><input name='Username'><input type='password' name='Password'></form>"); };
        RouterCore.resetGuardForTest(); check("N unknown plain form no submit",!RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,n1).verdict.equals("login-ok")&&!nPosted[0]);
        RouterCore.Transport n2=(m,u,bb,ref,x,jar,sess)->{ if(u.getPath().equals("/go"))nPosted[0]=true; return resp(200,"<form action='/go'><input name='Frm_Username'><input type='password' name='Frm_Password'></form>"); };
        RouterCore.resetGuardForTest(); nPosted[0]=false; check("N GET/no-method form no submit",RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,n2).verdict.equals("unknown-form")&&!nPosted[0]);
        check("N stripComments preserves http string",RouterCore.stripComments("var u='http://192.168.1.1/x'; // gone\nvar v=1;").contains("http://192.168.1.1/x"));
        check("N xml doctype rejected",RouterCore.parseXmlToken("<!DOCTYPE r [<!ENTITY x 'y'>]><ajax_response_xml_root>abc12345</ajax_response_xml_root>").isEmpty());
        check("N xml non-token shape rejected",RouterCore.parseXmlToken("<r><token>not a token!</token></r>").isEmpty()&&RouterCore.parseXmlToken("<root>ab</root>").isEmpty()&&RouterCore.parseXmlToken("<root>hello world</root>").isEmpty());
        RouterCore.Form hf=new RouterCore.Form(); hf.fields.add(new RouterCore.Field("Frm_Username","","text",false,false)); hf.fields.add(new RouterCore.Field("FakePasPassword","","password",false,false)); hf.fields.add(new RouterCore.Field("Frm_Password","","hidden",false,false)); hf.fields.add(new RouterCore.Field("frashnum","7","hidden",false,false));
        RouterCore.ScriptEvidence ev=new RouterCore.ScriptEvidence(); ev.fakeValue="__PASSWORD__"; ev.assignments.put("frashnum","999");
        RouterCore.Session sess=new RouterCore.Session(new URI("http://192.168.1.1/"),"a","secret",null,new ArrayList<>(),null);
        check("N Fake plaintext rejected",sess.buildFields(hf,ev,"hash")==null);
        ev.fakeValue=""; List<RouterCore.Field> built=sess.buildFields(hf,ev,"hash");
        check("N script does not override hidden",built!=null&&built.stream().anyMatch(ff->ff.name.equals("frashnum")&&ff.value.equals("7")));
        check("N hex alphabet not proof",RouterCore.analyzeScripts("var h='0123456789abcdef';sha256(Password+g_loginToken);",hf).formula==null);
        final int[] posts={0};
        RouterCore.Transport n3=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
          if(pp.equals("/go")&&"POST".equals(m)){posts[0]++;return resp(307,"","Location","/go2");}
          if(pp.equals("/go2")){if("POST".equals(m))posts[0]++;return resp(200,"Logout WAN");}
          return resp(404,""); };
        RouterCore.resetGuardForTest(); RouterCore.Result r307=RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,n3);
        check("N 307 no POST resend",posts[0]==1&&!r307.verdict.equals("login-ok"));
        RouterCore.Transport n4=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
          if(pp.equals("/go"))return resp(500,"Logout WAN DSL");
          return resp(404,""); };
        RouterCore.resetGuardForTest(); check("N HTTP500 weak marker not success",!RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,n4).verdict.equals("login-ok"));
        check("N stripComments regex quote",RouterCore.stripComments("var r=/\"/g; var u='/t/logintoken_lua.lua'; //x\nvar v=1;").contains("logintoken_lua"));
        check("N analyze conflicting endpoints",RouterCore.analyzeScripts("var a='/a/logintoken_lua.lua';var b='/b/logintoken_lua.lua';",hf).tokenEndpoint==null);
        check("N analyze val getter not assignment",!RouterCore.analyzeScripts("var x=$('#frashnum').val();",hf).assignments.containsKey("frashnum"));
        check("N analyze fake getter ignored",RouterCore.analyzeScripts("var x=$('#FakePasPassword').val();$('#Frm_Password').val(sha256(p));",hf).fakeValue==null);
        check("N analyze conflicting formula",RouterCore.analyzeScripts("sha256(Password+g_loginToken).toLowerCase();sha256(g_loginToken+Password).toUpperCase();",hf).formula==null);
        check("N ajax root text is token",RouterCore.parseXmlToken("<ajax_response_xml_root>12345678</ajax_response_xml_root>").equals("12345678"));
        RouterCore.Transport ext=(m,u,bb,ref,x,jar,sess2)->resp(302,"","Location","https://192.168.1.10/login?token=SECRETQ");
        RouterCore.resetGuardForTest(); RouterCore.Result rext=RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,ext);
        check("N external redirect diag no query",rext.verdict.equals("rejected")&&String.join(" ",rext.steps).contains("https://192.168.1.10:443/login")&&!String.join(" ",rext.steps).contains("SECRETQ"));
        // start.ghtml alone, no form/marker => unknown, not success (via 307 case verdict already) 
        check("https upgrade same host allowed",RouterCore.allowedTransition(URI.create("http://192.168.1.1/"),URI.create("https://192.168.1.1/")));
        check("https downgrade rejected",!RouterCore.allowedTransition(URI.create("https://192.168.1.1/"),URI.create("http://192.168.1.1/")));
        check("https upgrade other host rejected",!RouterCore.allowedTransition(URI.create("http://192.168.1.1/"),URI.create("https://192.168.1.10/")));
        RouterCore.Transport up=(m,u,bb,ref,x,jar,sess2)->{ if(u.getScheme().equals("http"))return resp(302,"","Location","https://192.168.1.1:443/"); return resp(200,"<html><title>ZXHN H168N V3.5</title></html>"); };
        RouterCore.resetGuardForTest(); RouterCore.Result rup=RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,up);
        check("302 http->https same router followed",rup.verdict.equals("no-login-form")&&String.join(" ",rup.steps).contains("HTTPS"));
        check("N cleartext gateway allowlist",RouterCore.connect("192.168.1.2","a","secret",null).verdict.equals("rejected"));
        // 1.1 fixes: verdict substrings, Fake ==, hidden user, scripts cap/truncated, cookie Expires
        check("N fake == comparison not assignment",RouterCore.analyzeScripts("document.getElementById('FakePasPassword').value == '';",hf).fakeValue==null);
        check("N assignment == not proof",!RouterCore.analyzeScripts("document.getElementById('frashnum').value == '7';",hf).assignments.containsKey("frashnum"));
        RouterCore.Form uf=new RouterCore.Form();
        uf.fields.add(new RouterCore.Field("userId","keepme","hidden",false,false));
        uf.fields.add(new RouterCore.Field("Frm_Username","","text",false,false));
        uf.fields.add(new RouterCore.Field("FakePasPassword","","password",false,false));
        uf.fields.add(new RouterCore.Field("Frm_Password","","hidden",false,false));
        ev.fakeValue=""; ev.assignments.clear();
        List<RouterCore.Field> ub=sess.buildFields(uf,ev,"hash");
        check("N hidden user field not overwritten",ub!=null&&ub.stream().anyMatch(ff->ff.name.equals("userId")&&ff.value.equals("keepme"))&&ub.stream().anyMatch(ff->ff.name.equals("Username")&&ff.value.equals("a")));
        check("N proven POST names only",ub!=null&&ub.stream().noneMatch(ff->ff.name.equals("Frm_Username")||ff.name.equals("Frm_Password")||ff.name.equals("FakePasPassword")));
        RouterCore.CookieJar jar2=new RouterCore.CookieJar();
        jar2.store(List.of("OLD=1; Expires=Wed, 21 Oct 2015 07:28:00 GMT; Path=/","NEW=1; Expires=Fri, 01 Jan 2100 00:00:00 GMT; Path=/"),new URI("http://192.168.1.1/"));
        String ch=jar2.header(new URI("http://192.168.1.1/"));
        check("N cookie Expires RFC1123 parsed",ch.contains("NEW=1")&&!ch.contains("OLD=1"));
        final boolean[] wPosted={false};
        RouterCore.Transport w=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var h=sha256(pwd+xmlObj).toLowerCase();document.getElementById('FakePasPassword').value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
          if(pp.equals("/go")){wPosted[0]=true;return resp(200,"<html>Logout want unwanted dslx</html>");}
          return resp(200,"<html>Logout want unwanted</html>"); };
        RouterCore.resetGuardForTest(); check("N verdict want is not WAN, form no error unknown",RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,w).verdict.equals("unknown-session")&&wPosted[0]);
        StringBuilder manyLinks=new StringBuilder("<html><head>");
        for(int i=0;i<13;i++)manyLinks.append("<script src='/js/s").append(i).append(".js'></script>");
        manyLinks.append("</head><body><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form></body></html>");
        final boolean[] mPosted={false};
        RouterCore.Transport mt=(m,u,bb,ref,x,jar,sess2)->{ if(u.getPath().equals("/go"))mPosted[0]=true; return resp(200,u.getPath().equals("/")?manyLinks.toString():"var x=1;"); };
        RouterCore.resetGuardForTest(); check("N >12 scripts fail closed",RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,mt).verdict.equals("unknown-form")&&!mPosted[0]);
        RouterCore.Transport tt=(m,u,bb,ref,x,jar,sess2)->{ if(u.getPath().equals("/go"))mPosted[0]=true;
          if(u.getPath().equals("/"))return resp(200,"<script src='/js/a.js'></script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          RouterCore.Resp rr=resp(200,"var u='/t/logintoken_lua.lua';"); rr.truncated=true; return rr; };
        RouterCore.resetGuardForTest(); mPosted[0]=false; check("N truncated script fail closed",RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,tt).verdict.equals("unknown-form")&&!mPosted[0]);
        // 1.7: relative script src without leading slash (Ahmed's 1.6
        // UnknownHostException: jquery/... on the https-upgraded page).
        check("R resolve jquery no slash inherits https host",
            RouterCore.resolveAgainst(URI.create("https://192.168.1.1:443/"),"jquery/jquery-1.7.2.min.js")
                .equals(URI.create("https://192.168.1.1:443/jquery/jquery-1.7.2.min.js")));
        check("R resolve relative in subdir",
            RouterCore.resolveAgainst(URI.create("https://192.168.1.1/login/page.ghtml"),"js/a.js?v=1#x")
                .equals(URI.create("https://192.168.1.1/login/js/a.js?v=1")));
        check("R resolve dotdot normalized",
            RouterCore.resolveAgainst(URI.create("https://192.168.1.1/login/page.ghtml"),"../jquery/a.js")
                .equals(URI.create("https://192.168.1.1/jquery/a.js")));
        check("R resolve protocol-relative judged external",
            !RouterCore.sameOrigin(URI.create("https://192.168.1.1/"),
                RouterCore.resolveAgainst(URI.create("https://192.168.1.1/"),"//evil.example/x.js")));
        final List<String> scriptUris=new ArrayList<>(); final boolean[] rPosted={false};
        RouterCore.Transport rt=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(u.getScheme().equals("http"))return resp(302,"","Location","https://192.168.1.1:443/");
          if(pp.equals("/")&&m.equals("POST")){rPosted[0]=true;return resp(200,"<html>Logout WAN DSL</html>");}
          if(pp.equals("/"))return resp(200,"<html><head><title>ZXHN H168N V3.5</title>"
            +"<script src='jquery/jquery-1.7.2.min.js'></script>"
            +"<script src=\"jquery/jquery.validate.min.js\"></script>"
            +"<script>var u='function_module/login_module/login_page/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script></head>"
            +"<body><form method='post' action=''><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form></body></html>");
          if(pp.startsWith("/jquery/")){scriptUris.add(u.toString());return resp(200,"var jq=1;");}
          if(pp.equals("/function_module/login_module/login_page/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
          return resp(404,""); };
        RouterCore.resetGuardForTest();
        RouterCore.Result rr=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,rt);
        check("R relative jquery scripts fetched from router https",scriptUris.equals(List.of(
            "https://192.168.1.1:443/jquery/jquery-1.7.2.min.js",
            "https://192.168.1.1:443/jquery/jquery.validate.min.js")));
        check("R relative token+action login ok",rr.verdict.equals("login-ok")&&rPosted[0]);
        check("R script diagnostics show host",String.join(" ",rr.steps).contains("https://192.168.1.1:443/jquery/jquery-1.7.2.min.js"));

        // 1.8: wider ZTE shapes, still fail-closed; sanitised fixture snippets
        check("F alias password var formula",RouterCore.analyzeScripts("var x9=FakePasPassword.value;Frm_Password.value=sha256(x9+g_loginToken).toUpperCase();",hf).formula!=null);
        check("F CryptoJS formula",RouterCore.analyzeScripts("var Password=FakePasPassword.value;Frm_Password.value=CryptoJS.SHA256(Password+g_loginToken).toLowerCase();",hf).formula!=null);
        RouterCore.ScriptEvidence dblEv=RouterCore.analyzeScripts("var Password=FakePasPassword.value;Frm_Password.value=sha256(sha256(Password).toUpperCase()+g_loginToken).toUpperCase();",hf);
        check("F double hash formula",dblEv.formula!=null&&dblEv.formula.doubleHash);
        check("F double hash no inner case unproven",RouterCore.analyzeScripts("var Password=FakePasPassword.value;sha256(sha256(Password)+g_loginToken).toUpperCase();",hf).formula==null);
        check("F unknown vars unproven",RouterCore.analyzeScripts("sha256(alpha+beta).toLowerCase();",hf).formula==null);
        check("F fake setAttribute empty", "".equals(RouterCore.analyzeScripts("document.getElementById('FakePasPassword').setAttribute('value','');",hf).fakeValue));
        check("F fake attr stars", "****".equals(RouterCore.analyzeScripts("$('#FakePasPassword').attr('value','****');",hf).fakeValue));
        check("F fake unknown rhs unproven",RouterCore.analyzeScripts("FakePasPassword.value=computeSomething();",hf).fakeValue==null);
        java.util.List<String> fx=RouterCore.fixtureSnippets("var Password='hunter2secret';var u='/x/logintoken_lua.lua?sid=ABC123';Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';var blob='AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA';");
        String fxj=String.join(" ",fx);
        check("F fixture shows code shape",fxj.contains("sha256(Password+g_loginToken)")&&fxj.contains("FakePasPassword"));
        check("F fixture redacts secrets",!fxj.contains("hunter2secret")&&!fxj.contains("ABC123")&&!fxj.contains("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"));
        // 1.9: Ahmed's real fixture shape. js-sha256 lowercase alphabet,
        // xmlObj=$(xml).text(), Password from Frm_Password,
        // SHA256Password=sha256(Password+xmlObj), webSubmitForm fields.
        String lib="var n='0123456789abcdef';var JS_SHA256_NO_COMMON_JS=1;l.sha224=d(!0);";
        // 2.0 exact contract from Ahmed's complete 1.9 fixture: definition
        // creates FORM method POST action="" id flogin as this.Form;
        // g_loginToken adds only Username, Password hash, action=login,
        // then LoginFormObj.Form.submit() (empty action = page itself).
        String wsDef="function webSubmitForm(){this.CreateNewSubmitForm=function(){var submitForm=document.createElement('FORM');"
            +"document.body.appendChild(submitForm);submitForm.method='POST';submitForm.action='';submitForm.id='flogin';return submitForm;};"
            +"this.createNewFormElement=function(elementName,elementValue){var newElement=document.createElement('INPUT');"
            +"newElement.setAttribute('name',elementName);newElement.setAttribute('value',elementValue);newElement.setAttribute('type','hidden');return newElement;};"
            +"this.addParameter=function(sName,sValue){var ele=this.createNewFormElement(sName,sValue);this.Form.appendChild(ele);};"
            +"this.Form=this.CreateNewSubmitForm();}";
        String gLogin=wsDef+"function g_loginToken(xml){var xmlObj=$(xml).text();var Password=$('#Frm_Password').val();"
            +"var SHA256Password=sha256(Password+xmlObj);var LoginFormObj=new webSubmitForm();"
            +"LoginFormObj.addParameter('Username',$('#Frm_Username').val());"
            +"LoginFormObj.addParameter('Password',SHA256Password);"
            +"LoginFormObj.addParameter('action','login');"
            +"LoginFormObj.Form.submit();}"
            +"var loadAllowAddr='/function_module/login_module/login_page/logintoken_lua.lua';";
        RouterCore.ScriptEvidence realEv=RouterCore.analyzeScripts(lib+gLogin,hf);
        check("G bare js-sha256 formula lower proven",realEv.formula!=null&&!realEv.formula.upper&&!realEv.formula.tokenFirst);
        check("G webSubmit complete fields+empty action",realEv.webSubmitComplete()&&"".equals(realEv.scriptAction)
            &&realEv.scriptFieldNames().equals(List.of("Username:user","Password:hash","action:literal")));
        check("G bare without library unproven",RouterCore.analyzeScripts(gLogin,hf).formula==null);
        check("G bare without addParameter tie unproven",RouterCore.analyzeScripts(lib
            +"function g_loginToken(xml){var xmlObj=$(xml).text();var Password=$('#Frm_Password').val();var SHA256Password=sha256(Password+xmlObj);}",hf).formula==null);
        // Same usage without the definition: empty action unproven.
        String gIncomplete=gLogin.replace(wsDef,"");
        RouterCore.ScriptEvidence incEv=RouterCore.analyzeScripts(lib+gIncomplete,hf);
        check("G webSubmit no definition incomplete",incEv.webSubmitPresent&&!incEv.webSubmitComplete()&&incEv.formula!=null);
        check("G empty action summary",realEv.summary().contains("action فارغ"));
        java.util.List<String> gfx=RouterCore.fixtureSnippets(lib+gLogin+"LoginFormObj.addParameter('Password','hunter2secret');");
        String gfxj=String.join(" ",gfx);
        check("G fixture shows all addParameter+action",gfxj.contains("addParameter('Username'")&&gfxj.contains("addParameter('Password',SHA256Password)")
            &&gfxj.contains("addParameter('action','login')")&&gfxj.contains("Form.submit()"));
        check("G fixture redacts literal password param",!gfxj.contains("hunter2secret"));
        final byte[][] gPosted={null}; final String[] gPath={""};
        RouterCore.Transport gt=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(u.getScheme().equals("http"))return resp(302,"","Location","https://192.168.1.1:443/");
          if(pp.equals("/")&&m.equals("POST")){gPosted[0]=bb;gPath[0]=pp;return resp(200,"<html>Logout WAN DSL</html>");}
          if(pp.equals("/"))return resp(200,"<html><head><title>ZXHN H168N V3.5</title><script>"+lib+gLogin+"</script></head>"
            +"<body><form method='post' action=''><input type='hidden' name='IF_LogOff' value='0'>"
            +"<input name='Frm_Username'><input type='password' name='Frm_Password'>"
            +"<input type='password' name='FakePasPassword'></form></body></html>");
          if(pp.equals("/function_module/login_module/login_page/logintoken_lua.lua"))
            return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>","Content-Type","text/xml");
          return resp(404,""); };
        RouterCore.resetGuardForTest();
        RouterCore.Result rg=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","p@ss word",null,gt);
        Map<String,List<String>> gf=form(gPosted[0]);
        check("G real-shape login ok via webSubmit",rg.verdict.equals("login-ok")&&gPath[0].equals("/"));
        check("G posted Username/Password hash lower",gf.getOrDefault("Username",List.of()).equals(List.of("admin"))
            &&gf.getOrDefault("Password",List.of()).equals(List.of(RouterCore.sha256Hex("p@ss word"+"tok12345"))));
        check("G posted script fields only",gf.getOrDefault("action",List.of()).equals(List.of("login"))
            &&gf.size()==3
            &&!gf.containsKey("Frm_Username")&&!gf.containsKey("Frm_Password")&&!gf.containsKey("FakePasPassword"));
        final boolean[] giPosted={false};
        RouterCore.Transport git=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/")&&m.equals("POST"))giPosted[0]=true;
          if(pp.equals("/"))return resp(200,"<html><head><title>ZXHN H168N V3.5</title><script>"+lib+gIncomplete+"</script></head>"
            +"<body><form method='post' action=''><input name='Frm_Username'><input type='password' name='Frm_Password'>"
            +"<input type='password' name='FakePasPassword'></form></body></html>");
          return resp(404,""); };
        RouterCore.resetGuardForTest();
        RouterCore.Result rgi=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","secret",null,git);
        check("G incomplete webSubmit sends nothing",rgi.verdict.equals("unknown-form")&&!giPosted[0]
            &&String.join(" ",rgi.steps).contains("addParameter('Username'"));
        // ---- Review fixes D1-D11 acceptance tests (add-only) ----
        // D1: real sanitised fixture read from disk, not built in this file.
        String fixtureHtml=readFixture("tests/fixtures/zte-zxhn-h168n-v3.5-login.html");
        String fixtureScripts=readFixture("tests/fixtures/zte-zxhn-h168n-v3.5-login-scripts.js");
        String fixtureReadme=readFixture("tests/fixtures/README.md");
        check("D1 fixture provenance date+firmware",
            fixtureReadme.contains("2026-12-25")&&fixtureReadme.contains("ZXHN H168N V3.5"));
        RouterCore.Form fixtureForm=RouterCore.chooseForm(fixtureHtml);
        check("D1 fixture form fields",fixtureForm!=null&&fixtureForm.isLoginForm()
            &&fixtureForm.has("Frm_Username")&&fixtureForm.has("Frm_Password")
            &&fixtureForm.has("FakePasPassword"));
        check("D1 fixture jquery relative scripts",
            fixtureHtml.contains("jquery/jquery-1.7.2.min.js")
            &&fixtureHtml.contains("jquery/jquery.validate.min.js"));
        RouterCore.ScriptEvidence fixtureEv=RouterCore.analyzeScripts(fixtureScripts,fixtureForm);
        check("D1 fixture token endpoint+formula+webSubmit",
            "/function_module/login_module/login_page/logintoken_lua.lua".equals(fixtureEv.tokenEndpoint)
            &&fixtureEv.formula!=null&&!fixtureEv.formula.upper&&!fixtureEv.formula.tokenFirst
            &&fixtureEv.webSubmitComplete()&&"".equals(fixtureEv.scriptAction)
            &&fixtureEv.scriptFieldNames().equals(List.of("Username:user","Password:hash","action:literal")));
        final byte[][] fxPosted={null};
        RouterCore.Transport fxt=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(u.getScheme().equals("http"))return resp(302,"","Location","https://192.168.1.1:443/");
          if(pp.equals("/")&&m.equals("POST")){fxPosted[0]=bb;return resp(200,"<html>Logout WAN DSL</html>");}
          if(pp.equals("/"))return resp(200,fixtureHtml.replace("</body>",
              "<script>"+fixtureScripts+"</script></body>"));
          if(pp.startsWith("/jquery/"))return resp(200,"var jq=1;");
          if(pp.equals("/function_module/login_module/login_page/logintoken_lua.lua"))
            return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>","Content-Type","text/xml");
          return resp(404,""); };
        RouterCore.resetGuardForTest();
        RouterCore.Result rfx=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","p@ss word",null,fxt);
        Map<String,List<String>> fxf=form(fxPosted[0]);
        check("D1 fixture login ok, script fields only",rfx.verdict.equals("login-ok")
            &&fxf.size()==3
            &&fxf.getOrDefault("Username",List.of()).equals(List.of("admin"))
            &&fxf.getOrDefault("Password",List.of()).equals(List.of(RouterCore.sha256Hex("p@ss word"+"tok12345")))
            &&fxf.getOrDefault("action",List.of()).equals(List.of("login")));
        check("D1 fixture diagnostics no secrets",
            rfx.steps.stream().noneMatch(x->x.contains("tok12345")||x.contains("p@ss")));

        // D4/U: https upgrade ports + path
        check("U1 https upgrade 8080->8443 allowed",
            RouterCore.allowedTransition(URI.create("http://192.168.1.1:8080/"),URI.create("https://192.168.1.1:8443/")));
        check("U2 https upgrade same port allowed",
            RouterCore.allowedTransition(URI.create("http://192.168.1.1:8080/"),URI.create("https://192.168.1.1:8080/")));
        check("U3 upgrade to another host still rejected",
            !RouterCore.allowedTransition(URI.create("http://192.168.1.1:8080/"),URI.create("https://192.168.1.10:8443/")));
        check("U4 upgrade keeps page path",
            RouterCore.resolveAgainst(URI.create("https://192.168.1.1:8443/login/index.ghtml"),"js/a.js")
                .equals(URI.create("https://192.168.1.1:8443/login/js/a.js")));

        // D3/S: success page carrying an unrelated change-password form
        RouterCore.Transport pw=(m,u,bb,ref,x,jar,sess2)->{
            String pp=u.getPath();
            if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;"
                +"Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script>"
                +"<form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'>"
                +"<input type='hidden' name='Frm_Password'></form>");
            if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
            if(pp.equals("/go"))return resp(200,"<html><a>Logout</a> DSL WAN"
                +"<form method='post' action='/acc'><input type='password' name='newPass'></form></html>");
            return resp(404,"");
        };
        RouterCore.resetGuardForTest();
        check("S1 success page with password form is login-ok",
            RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,pw).verdict.equals("login-ok"));
        check("S2 real login form still login-failed",
            RouterCore.chooseForm("<form method='post' action='/go'><input name='Frm_Username'>"
                +"<input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>")
                .isLoginForm());

        // D2/P: second webSubmitForm shape
        String lib2="var n='0123456789abcdef';var JS_SHA256_NO_COMMON_JS=1;l.sha224=d(!0);";
        String shape2=lib2+"function webSubmitForm(){this.Form=this.CreateNewSubmitForm();}"
            +"function g_loginToken(xml){var xmlObj=$(xml).text();var Password=$('#Frm_Password').val();"
            +"var SHA256Password=sha256(Password+xmlObj);var LoginFormObj=new webSubmitForm();"
            +"$('#Frm_Password').val(SHA256Password);"
            +"LoginFormObj.addParameter('Username',$('#Frm_Username').val());"
            +"LoginFormObj.addParameter('Password',$('#Frm_Password').val());"
            +"LoginFormObj.Form.submit();}";
        RouterCore.ScriptEvidence ev2=RouterCore.analyzeScripts(shape2,hf);
        check("P1 Frm_Password.value hash only when formula proven AND written into it",
            ev2.formula!=null&&ev2.scriptFieldNames().contains("Password:hash"));
        check("P2 still unproven without a formula",
            RouterCore.analyzeScripts("LoginFormObj.addParameter('Password',$('#Frm_Password').val());",hf)
                .scriptFieldNames().contains("Password:unknown"));

        // D5/T: slow scripts still leave time for the POST (~3s)
        final boolean[] posted2={false};
        RouterCore.Transport slow=(m,u,bb,ref,x,jar,sess2)->{
            String pp=u.getPath();
            if(pp.equals("/"))return resp(200,"<script src='/js/a.js'></script><script>var u='/t/logintoken_lua.lua';"
                +"function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();"
                +"FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'>"
                +"<input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
            if(pp.equals("/js/a.js")){Thread.sleep(3000);return resp(200,"var x=1;");}
            if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
            if(pp.equals("/go")){posted2[0]=true;return resp(200,"<html>Logout WAN DSL</html>");}
            return resp(404,"");
        };
        RouterCore.resetGuardForTest();
        RouterCore.Result rs=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,slow);
        check("T1 slow scripts still leave time for the POST",posted2[0]);
        check("T2 slow-script timeout is not reported as unreachable",
            !rs.verdict.equals("unreachable"));
        check("T3 deadline 45s + post reserve",
            RouterCore.TOTAL_DEADLINE_MS==45000L&&RouterCore.POST_RESERVE_MS==9000L);

        // D7/A: gateway allowlist single source + honest message
        check("A1 gateway allowlist is single source",
            RouterCore.isAllowedGateway("192.168.1.1")&&!RouterCore.isAllowedGateway("192.168.8.1")
            &&RouterCore.connect("192.168.8.1","a","b",null).verdict.equals("rejected"));
        check("A2 rejection message names the allowed set",
            RouterCore.connect("192.168.8.1","a","b",null).detail.contains("192.168.1.1"));

        // D9/R structural rule with narrow exceptions: any variable/property
        // literal of 6+ chars is redacted whatever its name, except paths,
        // the protocol allowlist and numbers; useful literals stay readable.
        check("R1 password field literal redacted",
            !String.join(" ",RouterCore.fixtureSnippets("var Password='hunter2secret';Frm_Password.value=sha256(Password+g_loginToken);"))
                .contains("hunter2secret"));
        check("R2 action login literal preserved",
            String.join(" ",RouterCore.fixtureSnippets(
                "function g_loginToken(xml){LoginFormObj.addParameter('action','login');"
                +"LoginFormObj.addParameter('Password','hunter2secret');}"))
                .contains("addParameter('action','login')"));
        check("R3 short var literal redacted whatever the name",
            !String.join(" ",RouterCore.fixtureSnippets(
                "var p='hunter2secret';Frm_Password.value=sha256(p+g_loginToken);"))
                .contains("hunter2secret"));
        check("R4 lua path literal preserved",
            String.join(" ",RouterCore.fixtureSnippets(
                "var path='/function_module/x.lua';function g_loginToken(xml){}"))
                .contains("/function_module/x.lua"));
        check("R5 property literal redacted, allowlist and number preserved",
            !String.join(" ",RouterCore.fixtureSnippets(
                "obj.x='hunter2secret';obj.method='POST';obj.id='flogin';obj.n='123456';"
                +"function g_loginToken(xml){}")).contains("hunter2secret")
            &&String.join(" ",RouterCore.fixtureSnippets(
                "obj.method='POST';obj.id='flogin';obj.n='123456';function g_loginToken(xml){}"))
                .contains("'POST'")
            &&String.join(" ",RouterCore.fixtureSnippets(
                "obj.method='POST';obj.id='flogin';obj.n='123456';function g_loginToken(xml){}"))
                .contains("'flogin'")
            &&String.join(" ",RouterCore.fixtureSnippets(
                "obj.method='POST';obj.id='flogin';obj.n='123456';function g_loginToken(xml){}"))
                .contains("'123456'"));
        check("R6 password param still redacted beside login",
            !String.join(" ",RouterCore.fixtureSnippets(
                "function g_loginToken(xml){LoginFormObj.addParameter('action','login');"
                +"LoginFormObj.addParameter('Password','hunter2secret');}"))
                .contains("hunter2secret"));

        // D6/C: TLS pinning fails closed without a store (last: restores store)
        RouterCore.setCertPinStore(null);
        boolean threw=false;
        try{
            RouterCore.applyTlsPinning(null,new URI("https://192.168.1.1/"),new ArrayList<>());
        }catch(java.security.cert.CertificateException e){threw=true;}
        check("C1 no pin store fails closed",threw);
        RouterCore.setCertPinStore(new RouterCore.CertPinStore(){
            final java.util.Map<String,String> mm=new java.util.HashMap<>();
            public String get(String h){return mm.get(h);} public void put(String h,String pp){mm.put(h,pp);}
        });
        boolean storePassed=false;
        try{
            RouterCore.applyTlsPinning(null,new URI("https://192.168.1.1/"),new ArrayList<>());
        }catch(NullPointerException e){storePassed=true; // reached c.setSSLSocketFactory: store check passed
        }catch(Exception e){storePassed=false;}
        check("C2 store present does not throw before handshake",storePassed);
        RouterCore.setCertPinStore(null);

        // ---- Reviewer tightening (add-only) ----
        // D2: no actual write into Frm_Password => unknown, blocks complete
        String shapeNoWrite=lib2+"function webSubmitForm(){this.Form=this.CreateNewSubmitForm();}"
            +"function g_loginToken(xml){var xmlObj=$(xml).text();var Password=$('#Frm_Password').val();"
            +"var SHA256Password=sha256(Password+xmlObj).toLowerCase();var LoginFormObj=new webSubmitForm();"
            +"LoginFormObj.addParameter('Username',$('#Frm_Username').val());"
            +"LoginFormObj.addParameter('Password',$('#Frm_Password').val());"
            +"LoginFormObj.Form.submit();}";
        RouterCore.ScriptEvidence evNW=RouterCore.analyzeScripts(shapeNoWrite,hf);
        check("P3 no hash write into Frm_Password stays unknown",
            evNW.scriptFieldNames().contains("Password:unknown")&&!evNW.webSubmitComplete());
        check("P4 write proof flag separates shapes",
            ev2.frmPasswordHashWritten&&!evNW.frmPasswordHashWritten);
        // _sessionTOKEN literal: not unknown, does not block completeness
        String shapeTok=lib+gLogin.replace("LoginFormObj.Form.submit();",
            "LoginFormObj.addParameter('_sessionTOKEN','abc123');LoginFormObj.Form.submit();");
        RouterCore.ScriptEvidence evTok=RouterCore.analyzeScripts(shapeTok,hf);
        check("P5 _sessionTOKEN literal not unknown, complete",
            evTok.scriptFieldNames().contains("_sessionTOKEN:literal")&&evTok.webSubmitComplete());
        String shapeTokVar="var _sessionTOKEN='xyz789';"+lib+gLogin.replace("LoginFormObj.Form.submit();",
            "LoginFormObj.addParameter('_sessionTOKEN',_sessionTOKEN);LoginFormObj.Form.submit();");
        RouterCore.ScriptEvidence evTokVar=RouterCore.analyzeScripts(shapeTokVar,hf);
        check("P6 _sessionTOKEN literal var not unknown, complete",
            evTokVar.scriptFieldNames().contains("_sessionTOKEN:literal")&&evTokVar.webSubmitComplete());
        // verdict: Frm_Username without Frm_Password on success page
        RouterCore.Transport su=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
          if(pp.equals("/go"))return resp(200,"<html><a>Logout</a> DSL WAN<form method='post' action='/acc'><input name='Frm_Username' value='admin'></form></html>");
          return resp(404,""); };
        RouterCore.resetGuardForTest();
        check("S3 success with Frm_Username but no Frm_Password is login-ok",
            RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,su).verdict.equals("login-ok"));
        // verdict: login form inside iframe (inline) still login-failed
        RouterCore.Transport sif=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
          if(pp.equals("/go"))return resp(200,"<html><a>Logout</a> DSL WAN<iframe><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='Frm_Password'></form></iframe></html>");
          return resp(404,""); };
        RouterCore.resetGuardForTest();
        check("S4 login form inside iframe no error unknown",
            RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,sif).verdict.equals("unknown-session"));
        // verdict: iframe src to login page blocks success claim
        final int[] sif2Gets={0};
        RouterCore.Transport sif2=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/")&&++sif2Gets[0]>1)return resp(200,"<html><a>Logout</a> DSL WAN<iframe src='/login.ghtml'></iframe></html>");
          if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
          if(pp.equals("/go"))return resp(200,"<html><a>Logout</a> DSL WAN<iframe src='/login.ghtml'></iframe></html>");
          if(pp.equals("/login.ghtml"))return resp(200,"<html>Logout WAN DSL</html>");
          return resp(404,""); };
        RouterCore.resetGuardForTest();
        check("S5 iframe src login blocks success claim",
            RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,sif2).verdict.equals("unknown-session"));
        // D5 timeouts: after POST unknown-session; before page unreachable;
        // after page unknown-form
        RouterCore.Transport tPost=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>");
          if(pp.equals("/go"))throw new SocketTimeoutException("read timed out");
          return resp(404,""); };
        RouterCore.resetGuardForTest();
        RouterCore.Result rTP=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,tPost);
        check("T4 timeout after POST is unknown-session",
            rTP.verdict.equals("unknown-session")&&rTP.detail.contains("مجهولة"));
        RouterCore.Transport tNone=(m,u,bb,ref,x,jar,sess2)->{ throw new SocketTimeoutException("connect timed out"); };
        RouterCore.resetGuardForTest();
        check("T5 timeout before page is unreachable",
            RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,tNone).verdict.equals("unreachable"));
        RouterCore.Transport tPage=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/"))return resp(200,"<script src='/js/a.js'></script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          throw new SocketTimeoutException("script read timed out"); };
        RouterCore.resetGuardForTest();
        check("T6 timeout after page, before POST, is unknown-form not unreachable",
            RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,tPage).verdict.equals("unknown-form"));
        // fixture reader fails clearly when absent
        boolean fixtureLoud=false;
        try{ readFixture("tests/fixtures/does-not-exist.html"); }
        catch(IllegalStateException e){ fixtureLoud=e.getMessage().contains("FIXTURE MISSING"); }
        check("D1 fixture missing fails loudly, no skip",fixtureLoud);
        // Diagnostic export path: JS redacts values before stringify;
        // native JsonCheck + assertNoSecrets only refuse, never modify.
        String diag="{\"verdict\":\"unknown-form\",\"detail\":\"password=hunter2secret "
            +"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa "
            +"http://192.168.1.1/login?session=xyz Frm_Username\"}";
        check("DIAG assert rejects unredacted secret/hash/url-query",!RouterBridge.assertNoSecrets(diag));
        String cleanDiag="{\"verdict\":\"unknown-form\",\"detail\":\"password=<redacted>، action:hidden، Frm_Password:password.\"}";
        check("DIAG redacted report passes assert and strict JSON",
            RouterBridge.assertNoSecrets(cleanDiag)&&JsonCheck.isValid(cleanDiag));
        String fieldList="حقول: IF_LogOff:hidden, Frm_Username:text, Frm_Password:password, FakePasPassword:password.";
        check("DIAG field name:type list passes assert (arabic/latin commas)",
            RouterBridge.assertNoSecrets(fieldList)
            &&RouterBridge.assertNoSecrets("Username:hidden، Password:hidden، action:hidden، _sessionTOKEN:hidden."));
        check("JSONCHECK raw newline in string invalid",!JsonCheck.isValid("{\"a\":\"x\ny\"}"));
        check("JSONCHECK closed string with escapes valid",JsonCheck.isValid("{\"a\":\"x\\n\\\"y\\\\\",\"b\":[1,-2.5e3,true,null]}"));
        check("JSONCHECK truncated payload invalid",!JsonCheck.isValid("{\"a\":\"x\""));
        check("JSONCHECK trailing comma invalid",!JsonCheck.isValid("{\"a\":1,}")&&!JsonCheck.isValid("[1,]"));
        check("JSONCHECK unclosed string at end invalid (report bug)",
            !JsonCheck.isValid("{\"message\":\"Password:<redacted> action:hidden},"));
        // Capture: GET-only, sanitised, no password/token values.
        boolean[] capPosted={false};
        RouterCore.Transport capT=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if("POST".equals(m))capPosted[0]=true;
          if(pp.equals("/"))return resp(200,"<html><head><title>ZXHN H168N V3.5</title></head><body>"
            +"<form method='post' action=''><input name='Frm_Username' value='admin'>"
            +"<input type='password' name='Frm_Password' value='hunter2secret'>"
            +"<input type='password' name='FakePasPassword'></form>"
            +"<script>var fw='V3.5.0_EG1T4_TE';var p='hunter2secret';function g_loginToken(xml){var xmlObj=$(xml).text();"
            +"var Password=$('#Frm_Password').val();var SHA256Password=sha256(Password+xmlObj);}</script>"
            +"<script src='/js/a.js'></script></body></html>");
          if(pp.equals("/js/a.js"))return resp(200,"var u='/function_module/login_module/login_page/logintoken_lua.lua';");
          if(pp.contains("logintoken"))return resp(200,"<ajax_response_xml_root>tok12345</ajax_response_xml_root>","Content-Type","text/xml; charset=UTF-8","Set-Cookie","SID=captureSecret99; Path=/");
          return resp(404,""); };
        String cap=RouterCore.captureTo(new URI("http://192.168.1.1/"),null,capT);
        check("CAPTURE sanitised no secrets, no POST, token structure only",
            !capPosted[0]&&!cap.contains("hunter2secret")&&!cap.contains("tok12345")
            &&cap.contains("V3.5.0_EG1T4_TE")&&cap.contains("Frm_Username:text")
            &&cap.contains("g_loginToken")&&cap.contains("value=<redacted>"));
        check("CAPTURE tokenRequest shape, cookie names only, preview redacted",
            cap.contains("\"tokenRequest\":{\"status\":200")
            &&cap.contains("\"contentType\":\"text/xml; charset=UTF-8\"")
            &&cap.contains("\"finalPath\":\"/function_module/login_module/login_page/logintoken_lua.lua\"")
            &&cap.contains("\"truncated\":false")&&cap.contains("\"cookieNames\":[\"SID\"]")
            &&cap.contains("[REDACTED-LEN:8]")&&!cap.contains("captureSecret99"));
        check("CAPTURE token preview redacts long runs with length",
            RouterCore.sanitizeTokenBodyPreview("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789").equals("[REDACTED-LEN:36]")
            &&RouterCore.sanitizeTokenBodyPreview("<r>ABCDEFGHIJKLMNOPQRST</r>").contains("[REDACTED-LEN:20]"));

        // Research contract: _sessionTmpToken -> _sessionTOKEN POST, action login.
        String shapeSession=lib+"var _sessionTmpToken='sessTmp99';var firmware='V3.5.0_EG1T4_TE';"+gLogin;
        RouterCore.ScriptEvidence evSess=RouterCore.analyzeScripts(shapeSession,hf);
        check("SESSION _sessionTmpToken extracted for _sessionTOKEN",
            evSess.scriptFieldNames().contains("_sessionTOKEN:literal")&&evSess.webSubmitComplete());
        check("FIRMWARE full build extracted",RouterCore.firmwareBuild(shapeSession).equals("V3.5.0_EG1T4_TE"));
        check("VERDICT explicit errors",RouterCore.explicitLoginError("<div id='login_err_msg'>bad</div>").equals("login_err_msg")
            &&RouterCore.explicitLoginError("<p>Wrong password</p>").equals("wrong")
            &&RouterCore.explicitLoginError("<p>Invalid user</p>").equals("invalid")
            &&RouterCore.explicitLoginError("<div id='login_err_msg'></div>").isEmpty());

        // Integration: session token + action in POST; explicit error verdict;
        // after-attempt first-300 sanitised diagnostic in steps.
        final byte[][] sessPosted={null};
        RouterCore.Transport sessT=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(u.getScheme().equals("http"))return resp(302,"","Location","https://192.168.1.1:443/");
          if(pp.equals("/")&&m.equals("POST")){sessPosted[0]=bb;return resp(200,"<html><div id='login_err_msg'>Wrong password sessTmp99</div><form method='post' action=''><input name='Frm_Username'><input type='password' name='Frm_Password'></form></html>");}
          if(pp.equals("/"))return resp(200,fixtureHtml.replace("</body>","<script>var _sessionTmpToken='sessTmp99';var fw='V3.5.0_EG1T4_TE';"+fixtureScripts+"</script></body>"));
          if(pp.startsWith("/jquery/"))return resp(200,"var jq=1;");
          if(pp.contains("logintoken"))return resp(200,"<ajax_response_xml_root>12345678</ajax_response_xml_root>");
          return resp(404,""); };
        RouterCore.resetGuardForTest();
        RouterCore.Result rSess=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,sessT);
        Map<String,List<String>> sessFields=form(sessPosted[0]);
        check("SESSION POST carries _sessionTOKEN and action=login",
            sessFields.getOrDefault("_sessionTOKEN",List.of()).equals(List.of("sessTmp99"))
            &&sessFields.getOrDefault("action",List.of()).equals(List.of("login")));
        check("VERDICT explicit wrong is failed + after300 sanitised",
            rSess.verdict.equals("login-failed")
            &&String.join(" ",rSess.steps).contains("أول 300 حرف منقاة")
            &&String.join(" ",rSess.steps).contains("نص خطأ صريح: موجود")
            &&!String.join(" ",rSess.steps).contains("sessTmp99")
            &&String.join(" ",rSess.steps).contains("V3.5.0_EG1T4_TE"));

        // Post-login exploration + verdict markers (synthetic-shape only).
        String synth=readFixture("tests/fixtures/post-login-synthetic.html");
        check("EXPLORE fixture labelled synthetic-shape",synth.contains("synthetic-shape")&&synth.contains("NOT a real capture")
            &&readFixture("tests/fixtures/README.md").contains("synthetic-shape"));
        List<String> expReq=new ArrayList<>();
        RouterCore.Transport expT=(m,u,bb,ref,x,jar,sess2)->{String pp=u.getPath();expReq.add(m+" "+pp);
          if(pp.equals("/status"))return resp(200,"<html><head><title>Status</title></head><body>Software Version: V3.5.0_EG1T4_TE <table><tr><td>DSL</td></tr><tr><td>WAN</td></tr></table><a href='/deep'>Deep</a></body></html>");
          if(pp.equals("/menu"))return resp(200,"<html><head><title>Menu</title></head><body>Menu</body></html>");
          if(pp.equals("/deep"))return resp(200,"<html><body>Deep <a href='/too-deep'>Too</a></body></html>");
          if(pp.equals("/too-deep"))return resp(200,"<html><body>Depth3 <a href='/way-too-deep'>WayTooDeep</a></body></html>");
          if(pp.equals("/way-too-deep"))return resp(200,"<html><body>Depth4 must not be fetched</body></html>");
          return resp(404,"");};
        RouterCore.Session expSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),expT);
        RouterCore.Resp expRoot=resp(200,synth); expRoot.uri=new URI("https://192.168.1.1/");
        String expJson=expSess.explorePostLogin(expRoot,15000L);
        check("EXPLORE GET-only same-origin no-query dangerous skipped firmware labelled",
            expReq.stream().allMatch(x->x.startsWith("GET "))
            &&!expReq.toString().contains("reboot")&&!expReq.toString().contains("reset")
            &&expJson.contains("\"firmware\":\"V3.5.0_EG1T4_TE\"")
            &&expJson.contains("\"firmwareSource\":\"/status\"")
            &&expJson.contains("خارج الأصل")&&expJson.contains("فيه query")
            &&expJson.contains("مسار ممنوع: reboot")&&expJson.contains("مسار ممنوع: reset")
            &&expJson.contains("\"tables\":1")&&expJson.contains("\"rows\":2")
            &&expJson.contains("\"title\":\"Status\"")
            &&expReq.toString().contains("/too-deep")&&!expReq.toString().contains("/way-too-deep")
            &&expJson.contains("\"security\":{\"cve\":\"CVE-2021-21735\"")
            &&expJson.contains("\"status\":\"affected\""));
        // cap 20
        StringBuilder expManyLinks=new StringBuilder("<html><body>"); for(int i=0;i<130;i++)expManyLinks.append("<a href='/p").append(i).append("'>x</a>"); expManyLinks.append("</body></html>");
        List<String> capReq=new ArrayList<>();
        RouterCore.Transport capT2=(m,u,bb,ref,x,jar,sess2)->{capReq.add(u.getPath());return resp(200,"<html><body>ok</body></html>");};
        RouterCore.Session capSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),capT2);
        RouterCore.Resp capRoot=resp(200,expManyLinks.toString()); capRoot.uri=new URI("https://192.168.1.1/");
        String capJson=capSess.explorePostLogin(capRoot,15000L);
        // Denylist segment boundaries: substring "del" in model must not block.
        check("EXPLORE denylist segment boundaries not substring",
            RouterCore.Session.exploreDenyToken("/device_model").isEmpty()
            &&RouterCore.Session.exploreDenyToken("/model").isEmpty()
            &&RouterCore.Session.exploreDenyToken("/settings").isEmpty()
            &&RouterCore.Session.exploreDenyToken("/admin123").isEmpty()
            &&RouterCore.Session.exploreDenyToken("/del_device").equals("del")
            &&RouterCore.Session.exploreDenyToken("/device-del").equals("del")
            &&RouterCore.Session.exploreDenyToken("/delete.html").equals("delete")
            &&RouterCore.Session.exploreDenyToken("/factory-reset").equals("factory")
            &&RouterCore.Session.exploreDenyToken("/reboot_now.lua").equals("reboot")
            &&RouterCore.Session.exploreDenyToken("/time_set").equals("set"));
        check("FIXTURE README G5 points to hardware proof",
            readFixture("tests/fixtures/README.md").contains("docs/hardware-proof.md")
            &&!readFixture("tests/fixtures/README.md").contains("بوابة G5 مفتوحة"));
        check("EXPLORE inventory page cap 90 + queue",capJson.contains("\"pagesFetched\":90")&&capReq.size()<=89+10&&capJson.contains("سقف 90 صفحة (الجرد العام)")&&capJson.contains("\"queue\":"));
        // budget
        RouterCore.Session budSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),capT2);
        int beforeBud=capReq.size();
        String budJson=budSess.explorePostLogin(expRoot,0L);
        check("EXPLORE budget stops budgetStop+queue",budJson.contains("وقفنا عند حد الميزانية")&&budJson.contains("\"budgetStop\":true")&&budJson.contains("\"queue\":[\"/")&&budJson.contains("\"budgetStop\":true")&&budJson.contains("\"pagesInventory\":1")
            // invariant: with the crawl's clock already spent, the priority
            // probes still ran. If they ever share the crawl's budget again,
            // this turns red.
            &&budJson.contains("\"dsl\":{\"attempted\":true")
            &&budJson.contains("\"lanPorts\":{\"attempted\":true"));
        // Priority + inventory detail + JSON/XML preview (synthetic).
        List<String> priReq=new ArrayList<>();
        RouterCore.Transport priT=(m,u,bb,ref,x,jar,sess2)->{String pp=u.getPath();priReq.add(pp);
          if(pp.equals("/devices"))return resp(200,"<html><head><title>Devices</title></head><body><table><tr><th>MAC</th><th>IP</th></tr><tr><td>AA:BB:CC:DD:EE:FF</td><td>192.168.1.9</td></tr></table><form method='post' action='/go?x=1'><input name='Frm_Password' type='password' value='hunter2secret'></form><a href='/wan'>WAN page</a></body></html>");
          if(pp.equals("/wan"))return resp(200,"{\"wan\":{\"password\":\"hunter2secret\",\"ip\":\"1.2.3.4\"}}","Content-Type","application/json");
          if(pp.equals("/dsl"))return resp(200,"<?xml version='1.0'?><dsl><snr>9</snr></dsl>","Content-Type","text/xml");
          if(pp.equals("/wifi"))return resp(200,"<html><body>WLAN SSID Home channel 6</body></html>");
          return resp(200,"<html><body>ok</body></html>");};
        RouterCore.Session priSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),priT);
        RouterCore.Resp priRoot=resp(200,"<html><body><a href='/wifi'>wifi</a><a href='/dsl'>dsl</a><a href='/wan'>wan</a><a href='/devices'>devices</a><a href='/other'>other</a></body></html>");
        priRoot.uri=new URI("https://192.168.1.1/");
        String priJson=priSess.explorePostLogin(priRoot,15000L);
        // /dsl matches a cited priority token, so it is fetched before the
        // heuristic order; the rest keep devices>wan>wifi.
        check("EXPLORE priority page from the sources is fetched first",
            priReq.contains("/dsl")&&priReq.contains("/devices")&&priReq.contains("/wan")&&priReq.contains("/wifi")
            &&priReq.indexOf("/dsl")<priReq.indexOf("/devices"));
        check("EXPLORE forms/tables/links/looksLike evidence sanitised",
            priJson.contains("\"forms\":[{\"action\":\"/go\",\"method\":\"POST\"")
            &&priJson.contains("\"name\":\"Frm_Password\",\"type\":\"password\"")
            &&priJson.contains("\"tablesDetail\":[{\"rows\":2,\"cols\":2,\"headers\":[\"MAC\",\"IP\"]}]")
            &&priJson.contains("\"links\":[{\"path\":\"/wan\",\"kind\":\"a\"")
            &&priJson.contains("\"kind\":\"devices\",\"heuristic\":true")
            &&priJson.contains("mac-address")&&!priJson.contains("hunter2secret"));
        check("EXPLORE JSON/XML preview keys sanitised",
            priJson.contains("\"dataKind\":\"json\"")&&priJson.contains("\"dataKeys\":[\"wan\",\"password\",\"ip\"]")
            &&priJson.contains("\"dataKind\":\"xml\"")&&priJson.contains("\"dataKeys\":\"dsl\"")
            &&!priJson.contains("hunter2secret")&&JsonCheck.isValid(priJson));
        check("EXPLORE textPreview 600 cap",
            RouterCore.Session.pageJson(resp(200,"<html><body>"+"x ".repeat(500)+"</body></html>"),1000).contains("\"textPreview\":\""+"x ".repeat(300)+"\""));
        // Structured fields + sentFields + attemptId / activity clearing.
        RouterCore.beginAttempt();
        RouterCore.recordRouterActivity("GET",new URI("https://192.168.1.1/"),200,5,10);
        int actBefore=RouterCore.routerActivityJson().size();
        String firstAttempt=RouterCore.currentAttemptId;
        RouterCore.beginAttempt();
        check("ACTIVITY cleared at attempt start, new attemptId",
            actBefore==1&&RouterCore.routerActivityJson().isEmpty()
            &&!RouterCore.currentAttemptId.equals(firstAttempt));
        RouterCore.Session fldSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"admin","pw",null,new ArrayList<>(),null);
        fldSess.formFields.addAll(List.of(
            new RouterCore.Field("IF_LogOff","0","hidden",false,false),
            new RouterCore.Field("_LuQUID_AccessDeviceRadio3","1","radio",false,false),
            new RouterCore.Field("Frm_Username","","text",false,false),
            new RouterCore.Field("Frm_Password","","password",false,false),
            new RouterCore.Field("FakePasPassword","","password",false,false)));
        fldSess.sentFields.addAll(List.of(
            new RouterCore.Field("Username","admin","hidden",false,false),
            new RouterCore.Field("Password","hashvalue","hidden",false,false),
            new RouterCore.Field("action","login","hidden",false,false),
            new RouterCore.Field("_sessionTOKEN","tokvalue","hidden",false,false)));
        RouterCore.Result fldR=fldSess.done("login-ok","ok");
        check("FIELDS structured five+action, sentFields names only, no values",
            fldR.fieldsJson.contains("\"name\":\"IF_LogOff\",\"type\":\"hidden\"")
            &&fldR.fieldsJson.contains("\"name\":\"Frm_Password\",\"type\":\"password\"")
            &&fldR.fieldsJson.contains("\"name\":\"action\",\"type\":\"hidden\"")
            &&fldR.sentFieldsJson.equals("[\"Username\",\"Password\",\"action\",\"_sessionTOKEN\"]")
            &&!fldR.fieldsJson.contains("hashvalue")&&!fldR.fieldsJson.contains("tokvalue")
            &&fldR.attemptId.equals(RouterCore.currentAttemptId)&&JsonCheck.isValid(fldR.fieldsJson));
        check("FIRMWARE pattern + labelled evidence",
            RouterCore.Session.firmwareEvidence("<p>Firmware Version V3.5.0_EG1T10_ETS</p>")[0].equals("V3.5.0_EG1T10_ETS")
            &&RouterCore.Session.firmwareEvidence("<p>build V3.5.0_EG1T4_TE here</p>")[0].equals("V3.5.0_EG1T4_TE")
            &&RouterCore.Session.firmwareEvidence("<p>nothing</p>")[0].isEmpty());
        // CVE-2021-21735 build verdict: affected/fixed/gap/unproven.
        check("CVE firmware security statuses",
            RouterCore.Session.firmwareSecurityStatus("V3.5.0_EG1T2_TE").equals("affected")
            &&RouterCore.Session.firmwareSecurityStatus("V3.5.0_EG1T4_TE").equals("affected")
            &&RouterCore.Session.firmwareSecurityStatus("V3.5.0_EG1T10_ETS").equals("fixed")
            &&RouterCore.Session.firmwareSecurityStatus("V3.5.0_EG1T12_ETS").equals("fixed")
            &&RouterCore.Session.firmwareSecurityStatus("V3.5.0_EG1T7_TE").equals("gap")
            &&RouterCore.Session.firmwareSecurityStatus("V3.5").equals("unproven")
            &&RouterCore.Session.firmwareSecurityStatus("").equals("unproven")
            &&RouterCore.Session.securityJson("V3.5.0_EG1T2_TE").contains("\"affectedAt\":\"V3.5.0_EG1T4_TE and earlier\"")
            &&RouterCore.Session.securityJson("V3.5.0_EG1T2_TE").contains("\"fixedIn\":\"V3.5.0_EG1T10_ETS\""));
        check("EXPLORE denylist wizard/pppoe/psk/passphrase/GetPassword segments",
            RouterCore.Session.exploreDenyToken("/wizard_page/wizard_pppoe_lua.lua").equals("wizard")
            &&RouterCore.Session.exploreDenyToken("/wizard_page/wizard_wlan_config_lua.lua").equals("wizard")
            &&RouterCore.Session.exploreDenyToken("/x/psk_value").equals("psk")
            &&RouterCore.Session.exploreDenyToken("/x/passphrase.html").equals("passphrase")
            &&RouterCore.Session.exploreDenyToken("/x/GetPassword").equals("getpassword"));
        // Frameset written from script + unclosed script + meta/location/
        // script-literal candidates + 302 seed: inventory must exceed 1.
        List<String> fsReq=new ArrayList<>();
        RouterCore.Transport fsT=(m,u,bb,ref,x,jar,sess2)->{String pp=u.getPath();fsReq.add(m+" "+pp);
          if(pp.equals("/home"))return resp(200,"<html><head><title>Home</title></head><body>Software Version V3.5.0_EG1T2_TE</body></html>");
          if(pp.equals("/menu.html"))return resp(200,"<html><body><a href='/devices.html'>Devices</a></body></html>");
          if(pp.equals("/devices.html"))return resp(200,"<html><body>Connected devices</body></html>");
          if(pp.equals("/status.html"))return resp(200,"<html><body>Status</body></html>");
          if(pp.equals("/wan.html"))return resp(200,"<html><body>WAN</body></html>");
          return resp(404,"");};
        RouterCore.Session fsSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),fsT);
        String fsRootHtml="<html><head><meta http-equiv='refresh' content='0;url=/status.html'></head><body>"
            +"<script>document.write(\"<frameset><frame src='/menu.html'></frameset>\");"
            +"var u='/wan.html'; top.location='/home'; var bad='/wizard_page/wizard_wlan_config_lua.lua';</script>"
            +"<script>var broken='/devices.html';"
            +"<input type='hidden' name='IF_LogOff' value='0'></body></html>";
        RouterCore.Resp fsRoot=resp(200,fsRootHtml); fsRoot.uri=new URI("https://192.168.1.1/");
        fsRoot.location="/home?session=should-not-send";
        String fsJson=fsSess.explorePostLogin(fsRoot,15000L);
        check("EXPLORE raw frameset/script/meta/location/302-seed inventory >1 page",
            fsReq.stream().allMatch(x->x.startsWith("GET "))
            &&fsReq.toString().contains("/menu.html")&&fsReq.toString().contains("/devices.html")
            &&fsReq.toString().contains("/status.html")&&fsReq.toString().contains("/wan.html")
            &&!fsReq.toString().contains("wizard")&&!fsReq.toString().contains("should-not-send")
            &&fsJson.contains("\"firmware\":\"V3.5.0_EG1T2_TE\"")
            &&fsJson.contains("\"status\":\"affected\"")
            &&fsJson.contains("\"structure\":{\"frameset\":1,\"frames\":1")
            &&fsJson.contains("\"scripts\":2")&&fsJson.contains("\"metaRefresh\":1")
            &&fsJson.contains("\"linksFound\":")&&JsonCheck.isValid(fsJson));
        List<String> seedReq=new ArrayList<>();
        RouterCore.Transport seedT=(m,u,bb,ref,x,jar,sess2)->{seedReq.add(u.getPath());return resp(200,"<html><body>Seeded</body></html>");};
        RouterCore.Session seedSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),seedT);
        RouterCore.Resp seedRoot=resp(200,"<html><body><input type='hidden' name='IF_LogOff'></body></html>");
        seedRoot.uri=new URI("https://192.168.1.1/"); seedRoot.location="/home";
        String seedJson=seedSess.explorePostLogin(seedRoot,15000L);
        // The two read-only evidence probes add their own requests after the walk.
        check("EXPLORE POST 302 Location seed fetched GET, inventory 2",
            seedReq.contains("/home")&&seedJson.contains("\"pagesFetched\":2")
            &&seedJson.contains("\"pagesInventory\":2"));
        check("EXPLORE forms hasValue/hasPasswordField no value leak",
            RouterCore.Session.pageJson(resp(200,"<html><body><form method='post' action='/go'><input name='a' type='text' value='hunter2secret'><input name='b' type='password'></form></body></html>"),100)
              .contains("\"hasPasswordField\":true")
            &&RouterCore.Session.pageJson(resp(200,"<html><body><form method='post' action='/go'><input name='a' type='text' value='hunter2secret'><input name='b' type='password'></form></body></html>"),100)
              .contains("\"name\":\"a\",\"type\":\"text\",\"hasValue\":true")
            &&!RouterCore.Session.pageJson(resp(200,"<html><body><form method='post' action='/go'><input name='a' type='text' value='hunter2secret'></form></body></html>"),100)
              .contains("hunter2secret"));
        // Ahmed-shaped post-login page: JS-built menu, no anchors,
        // home_t.lp in visible text, six cmapi errors in HTML, menu
        // paths only inside inline + external script literals.
        List<String> cmReq=new ArrayList<>(); List<Boolean> cmXhr=new ArrayList<>();
        RouterCore.Transport cmT=(m,u,bb,ref,x,jar,sess2)->{String pp=u.getPath();cmReq.add(m+" "+pp);cmXhr.add(x);
          if(pp.equals("/")&&x)return resp(200,"<html><body><a href='/xhr-only.html'>x</a>Changed</body></html>");
          if(pp.equals("/menu.js"))return resp(200,"var a='lan_devices.lp';var b=\"/wan_info.lua\";var c='usb_devices.gch?x=secret';");
          if(pp.equals("/home_t.lp"))return resp(200,"<html><body>Home V3.5.0_EG1T2_TE</body></html>");
          if(pp.equals("/device_list.lp"))return resp(200,"<html><body>Device List</body></html>");
          if(pp.equals("/wan_status.gch"))return resp(200,"<html><body>WAN</body></html>");
          if(pp.equals("/lan_devices.lp"))return resp(200,"<html><body>LAN Devices</body></html>");
          if(pp.equals("/wan_info.lua"))return resp(200,"<html><body>WAN info</body></html>");
          return resp(404,"");};
        RouterCore.Session cmSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),cmT);
        String cmRootHtml="<html><head><script src='/menu.js'></script>"
            +"<script>var d='device_list.lp';var w=\"wan_status.gch\";"
            +"var bad='/wizard_page/wizard_wlan_config_lua.lua';var q='wan_status.gch?session=secret';</script></head>"
            +"<body>Logout admin home_t.lp mmHome WAN Setting Firewall Device List WLAN Devices LAN Devices USB Devices More "
            +"Warning! WAN cmapi error Warning! WLAN cmapi error Warning! LAN cmapi error "
            +"Warning! USB cmapi error Warning! VoIP cmapi error Warning! Firewall cmapi error "
            +"©2008-2019 ZTE V3.5.0_EG1T2_TE <input type='hidden' name='IF_LogOff'></body></html>";
        RouterCore.Resp cmRoot=resp(200,cmRootHtml); cmRoot.uri=new URI("https://192.168.1.1/");
        String cmJson=cmSess.explorePostLogin(cmRoot,15000L);
        check("EXPLORE script-src/inline/visible lp-gch literals fetched, wizard/query rejected",
            cmReq.stream().allMatch(v->v.startsWith("GET "))
            &&cmReq.toString().contains("/menu.js")&&cmReq.toString().contains("/home_t.lp")
            &&cmReq.toString().contains("/device_list.lp")&&cmReq.toString().contains("/wan_status.gch")
            &&cmReq.toString().contains("/lan_devices.lp")&&cmReq.toString().contains("/wan_info.lua")
            &&!cmReq.toString().contains("wizard")&&!cmReq.toString().contains("usb_devices")
            &&!cmJson.contains("session=secret")&&JsonCheck.isValid(cmJson));
        check("EXPLORE candidate diagnostics scriptSources/literals/rejected/whyNothing",
            cmJson.contains("\"scriptSources\":[\"/menu.js\"]")
            &&cmJson.contains("\"literalCandidates\":[")
            &&cmJson.contains("\"device_list.lp\"")&&cmJson.contains("\"wan_status.gch\"")
            &&cmJson.contains("\"home_t.lp\"")
            &&cmJson.contains("\"candidate\":\"/wizard_page/wizard_wlan_config_lua.lua\"")
            &&cmJson.contains("مسار ممنوع: wizard")&&cmJson.contains("فيه query")
            &&cmJson.contains("\"whyNothing\":\"\""));
        check("EXPLORE cmapiErrors html location + one xhrProbe changed",
            cmJson.contains("\"cmapiErrors\":[{\"label\":\"WAN\",\"location\":\"html\"}")
            &&cmJson.contains("{\"label\":\"Firewall\",\"location\":\"html\"}")
            &&cmJson.contains("\"xhrProbe\":{\"attempted\":true,\"status\":200")
            &&cmJson.contains("\"changed\":true}")
            &&cmXhr.stream().filter(v->v).count()==1
            &&cmJson.contains("\"status\":\"affected\""));
        check("EXPLORE cmapi script location + whyNothing empty page",
            RouterCore.Session.cmapiErrors("<script>var e='WAN cmapi error';</script><body>LAN cmapi error</body>").size()==2
            &&RouterCore.Session.cmapiErrors("<script>var e='WAN cmapi error';</script>").get(0)[1].equals("script"));
        List<String> emptyReq=new ArrayList<>();
        RouterCore.Transport emptyT=(m,u,bb,ref,x,jar,sess2)->{emptyReq.add(m+" "+u.getPath()+" xhr="+x);return resp(200,"<html><body>Now</body></html>");};
        RouterCore.Session emptySess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),emptyT);
        RouterCore.Resp emptyRoot=resp(200,""); emptyRoot.uri=new URI("https://192.168.1.1/");
        String emptyJson=emptySess.explorePostLogin(emptyRoot,15000L);
        check("EXPLORE empty page whyNothing + xhrProbe once",
            emptyJson.contains("no link, script-source, script-literal or visible-filename candidates")
            &&emptyJson.contains("\"attempted\":true")
            &&emptyReq.stream().filter(v->v.contains("xhr=true")).count()==1);
        // verdict markers: IF_LogOff session, logout in script alone not ok
        RouterCore.Session vSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),null);
        RouterCore.Resp vOk=resp(200,"<html><body><input type='hidden' name='IF_LogOff' value='secretvalue99'></body></html>"); vOk.uri=new URI("https://192.168.1.1/");
        RouterCore.Result vR=vSess.verdict(vOk);
        check("VERDICT IF_LogOff marker login-ok with type/location/sample sanitised",
            vR.verdict.equals("login-ok")&&vR.verdictMarkersJson.contains("\"type\":\"IF_LogOff\"")
            &&vR.verdictMarkersJson.contains("\"location\":\"hidden-input\"")
            &&!vR.verdictMarkersJson.contains("secretvalue99"));
        RouterCore.Resp vScript=resp(200,"<html><head><script>var x='logout DSL WAN';</script></head><body>Hello</body></html>"); vScript.uri=new URI("https://192.168.1.1/");
        RouterCore.Result vSR=vSess.verdict(vScript);
        check("VERDICT logout in script alone is not login-ok",
            !vSR.verdict.equals("login-ok")&&vSR.verdictMarkersJson.equals("[]"));
        // ---- Gemini review findings, added 2026-12-25 (add-only) ----
        // 1) A firmware that echoes the RAW password back must be scrubbed,
        //    not only the sha256 hash.
        String echoed=RouterCore.afterAttemptDiagnostic(
            resp(200,"<html><body>Login failed for password hunter2plain - try again</body></html>"),
            "9f2c8e1b7a4d6c3e5f8091726354a8b9c0d1e2f3a4b5c6d7e8f901a2b3c4d5e6",
            "hunter2plain","tok-123456789",null);
        check("SECRET raw password echoed by firmware is scrubbed",
            !echoed.contains("hunter2plain")&&echoed.contains("[REDACTED]"));
        // 2) Wi-Fi material keys the CVE leaks are redacted in data previews.
        String pskPreview=RouterCore.Session.dataPreview("{\"PreSharedKey\":\"wpaSecretValue\",\"SSID\":\"HomeNet\"}","application/json");
        check("SECRET dataPreview redacts PreSharedKey",
            !pskPreview.contains("wpaSecretValue"));
        check("SECRET dataPreview redacts KeyPassphrase and psk",
            !RouterCore.Session.dataPreview("{\"KeyPassphrase\":\"kpSecretValue\"}","application/json").contains("kpSecretValue")
            &&!RouterCore.Session.dataPreview("{\"psk\":\"pskSecretValue\"}","application/json").contains("pskSecretValue"));
        // 3) The native export gate refuses a payload carrying Wi-Fi material.
        check("SECRET assertNoSecrets refuses psk/passphrase keys",
            !RouterBridge.assertNoSecrets("{\"psk\":\"abcd1234\"}")
            &&!RouterBridge.assertNoSecrets("{\"KeyPassphrase\":\"abcd1234\"}")
            &&!RouterBridge.assertNoSecrets("{\"wlan_pass\":\"abcd1234\"}")
            &&RouterBridge.assertNoSecrets("{\"psk\":\"<redacted>\"}"));
        // 3b) The gate must not refuse a legitimate report: the form's own
        //     field list ("Frm_Password:password") is evidence, not a secret.
        check("SECRET assertNoSecrets allows field name:type evidence",
            RouterBridge.assertNoSecrets("{\"fields\":[\"IF_LogOff:hidden\",\"Frm_Username:text\",\"Frm_Password:password\",\"FakePasPassword:password\"]}")
            &&RouterBridge.assertNoSecrets("{\"fields\":[{\"name\":\"Frm_Password\",\"type\":\"password\"}]}"));
        // 4) Query-bearing candidates are recorded as evidence (parameter
        //    names only) and are never fetched.
        List<String> qReq=new ArrayList<>();
        RouterCore.Transport qT=(m,u,bb,ref,x,jar,sess2)->{qReq.add(u.getPath());return resp(200,"<html><body>ok</body></html>");};
        RouterCore.Session qSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),qT);
        RouterCore.Resp qRoot=resp(200,"<html><body><a href='/menu_view?type=menuView&tag=7&secret=abc'>Menu</a><a href='/plain'>Plain</a></body></html>");
        qRoot.uri=new URI("https://192.168.1.1/");
        String qJson=qSess.explorePostLogin(qRoot,15000L);
        check("EXPLORE query candidates recorded by name only and never fetched",
            qJson.contains("\"queryCandidates\":[\"/menu_view?type&tag&secret\"]")
            &&!qReq.contains("/menu_view")&&!qJson.contains("abc\""));
        // 5) The one allowed navigation endpoint: getpage.lua with pid and
        //    nextPage only; every other query path stays refused, and the
        //    resolved nextPage passes the dangerous-path denylist.
        check("NAV allows getpage.lua with pid and the firmware's nextpage",
            RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?pid=101&nextpage=ManagDiag_UsrCfgMgr_t.lp")).isEmpty()
            &&RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?nextpage=root.lp")).isEmpty()
            &&RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?pid=2000&nextpage=Internet_Dsl_t.lp")).isEmpty());
        check("NAV refuses every other query path and a bare endpoint",
            !RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/menu_view?type=menuView")).isEmpty()
            &&!RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua")).isEmpty());
        check("NAV allows the firmware's Menu3Location menu-state hint",
            RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?pid=123&nextpage=ManagDiag_LogManag_t.lp&Menu3Location=0")).isEmpty()
            &&!RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?pid=123&nextpage=a.lp&Menu3Location=x")).isEmpty());
        check("NAV refuses extra, malformed and escaping parameters",
            !RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?pid=2000&cmd=reboot")).isEmpty()
            &&!RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?pid=abc&nextPage=root.lp")).isEmpty()
            &&!RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?nextpage=..%2Fetc%2Fpasswd")).isEmpty()
            &&!RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?pid=1&pid=2&nextPage=root.lp")).isEmpty());
        check("NAV applies the denylist to the resolved nextPage",
            !RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?nextpage=factory_reset.lp")).isEmpty()
            &&!RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?pid=1&nextpage=del_device.lp")).isEmpty()
            &&!RouterCore.Session.navQueryReason(new URI("https://192.168.1.1/getpage.lua?pid=1&nextpage=reboot.lp")).isEmpty());
        // 5b) End to end through the real queue: the endpoint is fetched,
        //     its parameter names and resolved nextPage land in the report,
        //     and a denylisted nextPage is never requested.
        List<String> navReq=new ArrayList<>();
        RouterCore.Transport nT=(m,u,bb,ref,x,jar,sess2)->{navReq.add(u.getPath()+(u.getRawQuery()==null?"":"?"+u.getRawQuery()));
            return resp(200,"<html><body><table><tr><td>WAN</td></tr></table></body></html>");};
        RouterCore.Session nSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),nT);
        RouterCore.Resp nRoot=resp(200,"<html><body><a href='/getpage.lua?pid=2000&nextpage=Internet_Dsl_t.lp'>WAN</a>"
            +"<a href='/getpage.lua?nextPage=factory_reset.lp'>Reset</a><a href='/status?x=1'>s</a></body></html>");
        nRoot.uri=new URI("https://192.168.1.1/");
        String nJson=nSess.explorePostLogin(nRoot,45000L);
        check("NAV fetches the endpoint and records params plus nextPage",
            navReq.contains("/getpage.lua?pid=2000&nextpage=Internet_Dsl_t.lp")
            &&nJson.contains("{\"path\":\"/getpage.lua\",\"params\":[\"pid\",\"nextpage\"],\"pid\":\"2000\",\"nextPage\":\"Internet_Dsl_t.lp\"")
            &&nJson.contains("\"pagesFetched\":2")
            &&nJson.contains("\"navAllowed\":{\"endpoint\":\"getpage.lua\",\"params\":[\"pid\",\"nextpage\"]"));
        check("NAV never fetches a denylisted nextPage and keeps the rest as evidence",
            !navReq.toString().contains("factory_reset.lp")
            &&nJson.contains("مسار ممنوع في nextpage")
            &&nJson.contains("\"/status?x\""));
        // 6) Published-candidate probes: a page is kept only when its
        //    documented marker is in the response; otherwise غير متاح.
        List<String> prReq=new ArrayList<>();
        RouterCore.Transport prT=(m,u,bb,ref,x,jar,sess2)->{
            prReq.add(m+" "+u.getPath()+(u.getRawQuery()==null?"":"?"+u.getRawQuery()));
            String p2=u.getPath();
            if(p2.endsWith("internet_dsl_interface_lua.lua"))
                return resp(200,"<ajax_response><OBJ_DSLINTERFACE_ID><Downstream_current_rate>48.1</Downstream_current_rate>"
                    +"<Downstream_noise_margin>6.4</Downstream_noise_margin></OBJ_DSLINTERFACE_ID></ajax_response>","Content-Type","text/xml");
            if(p2.endsWith("lanStatus_lua.lua"))
                return resp(200,"<ajax_response><OBJ_ETH_ID><Status>Up</Status><LinkSpeed>1000</LinkSpeed></OBJ_ETH_ID></ajax_response>","Content-Type","text/xml");
            String q2=u.getRawQuery()==null?"":u.getRawQuery();
            if(q2.contains("Basic_clients_lua.lua"))
                return resp(200,"<ajax_response><OBJ_CLIENTS_ID><MAC>AA:BB</MAC></OBJ_CLIENTS_ID></ajax_response>","Content-Type","text/xml");
            if(q2.contains("Internet_WANInfo_lua.lua"))
                return resp(200,"<ajax_response><OBJ_TOTALSPEED_ID><TotalUpRate>1</TotalUpRate></OBJ_TOTALSPEED_ID></ajax_response>","Content-Type","text/xml");
            return resp(200,"<html><body>ok</body></html>");};
        RouterCore.Session prSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),prT);
        RouterCore.Resp prRoot=resp(200,"<html><body>shell</body></html>"); prRoot.uri=new URI("https://192.168.1.1/");
        String prJson=prSess.explorePostLogin(prRoot,45000L);
        check("PROBE DSL chain opens the page first then the data handler",
            prReq.toString().contains("GET /getpage.lua?pid=1002&nextpage=Internet_AdminInternetStatus_DSL_t.lp")
            &&prReq.toString().contains("GET /common_page/internet_dsl_interface_lua.lua")
            &&prJson.contains("\"dsl\":{\"attempted\":true")
            &&prJson.contains("\"found\":true")
            &&prJson.contains("\"Downstream_current_rate\":\"48.1\"")
            &&prJson.contains("\"Downstream_noise_margin\":\"6.4\""));
        check("PROBE LAN ports read as ports, published candidates no longer probed",
            prJson.contains("\"lanPorts\":{\"attempted\":true")
            &&prJson.contains("\"LinkSpeed\":\"1000\"")
            &&prJson.contains("\"fieldCount\":")
            &&!prJson.contains("Basic_clients_lua.lua")
            &&!prJson.contains("Internet_WANInfo_lua.lua"));
        // Same probes with no marker anywhere: nothing is invented.
        RouterCore.Transport prT2=(m,u,bb,ref,x,jar,sess2)->resp(200,"<html><body>no markers here</body></html>");
        RouterCore.Session prSess2=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),prT2);
        String prJson2=prSess2.explorePostLogin(prRoot,45000L);
        check("PROBE without a marker stays غير متاح with no fields",
            prJson2.contains("\"dsl\":{\"attempted\":true")&&prJson2.contains("\"found\":false")
            &&!prJson2.contains("\"fields\":")&&!prJson2.contains("\"fieldCount\":"));
        // Setting-changing handlers are never executed by discovery.
        check("DENY deviceManag and accountManag handlers",
            RouterCore.Session.exploreDenyToken("/common_page/deviceManag_lua.lua").equals("devicemanag")
            &&RouterCore.Session.exploreDenyToken("/common_page/accountManag_lua.lua").equals("accountmanag"));
        // 7) A page the menu named that 404s on its bare path is retried
        //    once through the navigation wrapper, same page name, and the
        //    retry is recorded with the pid the firmware served.
        List<String> rtReq=new ArrayList<>();
        RouterCore.Transport rtT=(m,u,bb,ref,x,jar,sess2)->{
            String p2=u.getPath(); String q2=u.getRawQuery()==null?"":u.getRawQuery();
            rtReq.add(p2+(q2.isEmpty()?"":"?"+q2));
            if(p2.equals("/getpage.lua"))return resp(200,"<html><body><OBJ_CLIENTS_ID></OBJ_CLIENTS_ID></body></html>");
            if(p2.endsWith("arpTable_t.lp"))return resp(404,"no");
            return resp(200,"<html><body>ok</body></html>");};
        RouterCore.Session rtSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),rtT);
        RouterCore.Resp rtRoot=resp(200,"<html><body><a href='/ManagDiag_arpTable_t.lp'>ARP</a></body></html>");
        rtRoot.uri=new URI("https://192.168.1.1/");
        String rtJson=rtSess.explorePostLogin(rtRoot,45000L);
        check("EXPLORE a menu page that 404s is retried once through getpage.lua",
            rtReq.contains("/ManagDiag_arpTable_t.lp")
            &&rtReq.stream().anyMatch(v->v.startsWith("/getpage.lua?")&&v.endsWith("nextpage=ManagDiag_arpTable_t.lp"))
            &&rtReq.stream().filter(v->v.endsWith("nextpage=ManagDiag_arpTable_t.lp")).count()<=2);
        check("EXPLORE the retry is recorded and priority pages are counted apart",
            rtJson.contains("\"origin\":\"menu-retry\"")
            &&rtJson.contains("\"pagesPriority\":")&&rtJson.contains("\"pagesInventory\":"));
        // 8) The startup failure paths now say what actually failed, and the
        //    text is report-safe: type + short message, no query, capped.
        String ft=RouterCore.failureText(new java.net.URISyntaxException("http://192.168.1.1/x?a=b&password=secret","bad path"));
        check("FAILURE text carries the type and strips the query",
            ft.startsWith("URISyntaxException")&&!ft.contains("?")&&!ft.contains("a=b"));
        String ft2=RouterCore.failureText(new java.io.IOException("password=abc123 failed"));
        check("FAILURE text redacts a credential-shaped message",
            ft2.contains("IOException")&&!ft2.contains("abc123")&&ft2.contains("<redacted>"));
        String ft3=RouterCore.failureText(new java.io.IOException(new String(new char[400]).replace('\0','x')));
        check("FAILURE text is capped",ft3.length()<=140&&ft3.endsWith("…"));
        // 9) One guard for connect and capture: a second owner is refused
        //    until the first releases.
        check("GUARD connect and capture cannot overlap",
            RouterBridge.acquireConnectGuard()&&!RouterBridge.acquireConnectGuard());
        RouterBridge.releaseConnectGuard();
        check("GUARD is released for the next owner",RouterBridge.acquireConnectGuard());
        RouterBridge.releaseConnectGuard();
        // 10) Field extraction reads the firmware's own block, whatever the
        //     element names are, and drops secret-shaped ones.
        String xmlChild="<ajax_response><OBJ_DSLINTERFACE_ID><Downstream_current_rate>48.1</Downstream_current_rate>"
            +"<SNR_Margin>6.4</SNR_Margin><WlanPassphrase>topsecret</WlanPassphrase></OBJ_DSLINTERFACE_ID></ajax_response>";
        String fj=RouterCore.Session.fieldsJson(xmlChild,"OBJ_DSLINTERFACE_ID");
        check("FIELDS reads child elements generically and skips secrets",
            fj.contains("\"Downstream_current_rate\":\"48.1\"")&&fj.contains("\"SNR_Margin\":\"6.4\"")
            &&!fj.contains("topsecret"));
        String xmlAttr="<OBJ_ETH_ID Instance=\"1\" Status=\"Up\" LinkSpeed=\"1000\" />";
        String fa=RouterCore.Session.fieldsJson(xmlAttr,"OBJ_ETH_ID");
        check("FIELDS falls back to attributes when the block has no children",
            fa.contains("\"Status\":\"Up\"")&&fa.contains("\"LinkSpeed\":\"1000\""));
        // 11) A page the menu listed without a pid is retried with the pid
        //     the firmware served in the same session.
        List<String> pidReq=new ArrayList<>();
        RouterCore.Transport pidT=(m,u,bb,ref,x,jar,sess2)->{
            String p2=u.getPath(); String q2=u.getRawQuery()==null?"":u.getRawQuery();
            pidReq.add(p2+(q2.isEmpty()?"":"?"+q2));
            if(p2.equals("/getpage.lua")&&q2.contains("pid=1002")&&q2.contains("nextpage=Localnet_LanMgrIpv4_t.lp"))
                return resp(200,"<html><body>lan</body></html>");
            if(p2.equals("/getpage.lua")&&q2.contains("ManagDiag_arpTable_t.lp"))return resp(200,"<html><body>arp</body></html>");
            if(p2.endsWith("arpTable_t.lp"))return resp(404,"no");
            return resp(200,"<html><body>ok</body></html>");};
        RouterCore.Session pidSess=new RouterCore.Session(new URI("https://192.168.1.1/"),"","",null,new ArrayList<>(),pidT);
        RouterCore.Resp pidRoot=resp(200,"<html><body><a href='/getpage.lua?pid=1002&nextpage=Localnet_LanMgrIpv4_t.lp'>lan</a>"
            +"<a href='/ManagDiag_arpTable_t.lp'>arp</a></body></html>");
        pidRoot.uri=new URI("https://192.168.1.1/");
        String pidJson=pidSess.explorePostLogin(pidRoot,45000L);
        check("RETRY reuses the pid the firmware served",
            pidReq.contains("/getpage.lua?pid=1002&nextpage=ManagDiag_arpTable_t.lp")
            &&pidJson.contains("\"origin\":\"menu-retry\""));
        System.out.println("MockRouterTest: "+passed+" passed, "+failed+" failed");
        if(failed>0)System.out.println(failures);
        System.exit(failed>0?1:0);
    }
}
