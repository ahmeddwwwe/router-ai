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
            if(path.equals("/token.xml"))return resp(200,"<?xml version='1.0'?><root><g_loginToken>tok12345</g_loginToken></root>","Content-Type","text/xml");
            if(path.equals("/login/submit.ghtml")){posted[0]=body;referer[0]=String.valueOf(ref);return resp(302,"","Location","/start.ghtml");}
            if(path.equals("/start.ghtml"))return resp(200,"<html><body><a>Logout</a> DSL WAN</body></html>");
            return resp(404,"no");
        };
        RouterCore.resetGuardForTest();
        RouterCore.Result r=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","p@ss word",null,a);
        check("A verdict login-ok",r.verdict.equals("login-ok"));
        Map<String,List<String>> f=form(posted[0]);
        check("A Frm_Username",f.getOrDefault("Frm_Username",List.of()).equals(List.of("admin")));
        check("A hash pass+token lower",f.getOrDefault("Frm_Password",List.of()).equals(List.of(RouterCore.sha256Hex("p@ss word"+"tok12345"))));
        check("A Fake empty",f.getOrDefault("FakePasPassword",List.of()).equals(List.of("")));
        check("A no legacy Username/Password",!f.containsKey("Username")&&!f.containsKey("Password"));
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
            if(p.equals("/t/logintoken_lua.lua"))return resp(200,"<root><loginToken>ABC12345</loginToken></root>","Content-Type","text/xml");
            if(p.equals("/go")){cPosted[0]=body;return resp(200,"<html>Logout WAN DSL</html>");}
            return resp(404,"");
        };
        RouterCore.resetGuardForTest();
        RouterCore.Result rc=RouterCore.connectTo(new URI("http://192.168.1.1/"),"admin","pw",null,c);
        check("C token+pass upper",form(cPosted[0]).getOrDefault("Frm_Password",List.of()).equals(List.of(RouterCore.sha256Hex("ABC12345pw").toUpperCase(Locale.ROOT))));
        check("C login ok",rc.verdict.equals("login-ok"));

        check("origin prefix trap",!RouterCore.sameOrigin(URI.create("http://192.168.1.1/"),URI.create("http://192.168.1.10/")));
        check("xml token structural",RouterCore.parseXmlToken("<r><g_loginToken>abc12345</g_loginToken></r>").equals("abc12345"));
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
        check("N xml doctype rejected",RouterCore.parseXmlToken("<!DOCTYPE r [<!ENTITY x 'y'>]><r><g_loginToken>abc12345</g_loginToken></r>").isEmpty());
        check("N xml generic token rejected",RouterCore.parseXmlToken("<r><token>abc12345</token></r>").isEmpty());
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
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<r><g_loginToken>tok12345</g_loginToken></r>");
          if(pp.equals("/go")){posts[0]++;return resp(307,"","Location","/go2");}
          if(pp.equals("/go2")){posts[0]++;return resp(200,"Logout WAN");}
          return resp(404,""); };
        RouterCore.resetGuardForTest(); RouterCore.Result r307=RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,n3);
        check("N 307 no POST resend",posts[0]==1&&!r307.verdict.equals("login-ok"));
        RouterCore.Transport n4=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=FakePasPassword.value;Frm_Password.value=sha256(Password+g_loginToken).toLowerCase();FakePasPassword.value='';}</script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<r><g_loginToken>tok12345</g_loginToken></r>");
          if(pp.equals("/go"))return resp(500,"Logout WAN DSL");
          return resp(404,""); };
        RouterCore.resetGuardForTest(); check("N HTTP500 weak marker not success",!RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,n4).verdict.equals("login-ok"));
        check("N stripComments regex quote",RouterCore.stripComments("var r=/\"/g; var u='/t/logintoken_lua.lua'; //x\nvar v=1;").contains("logintoken_lua"));
        check("N analyze conflicting endpoints",RouterCore.analyzeScripts("var a='/a/logintoken_lua.lua';var b='/b/logintoken_lua.lua';",hf).tokenEndpoint==null);
        check("N analyze val getter not assignment",!RouterCore.analyzeScripts("var x=$('#frashnum').val();",hf).assignments.containsKey("frashnum"));
        check("N analyze fake getter ignored",RouterCore.analyzeScripts("var x=$('#FakePasPassword').val();$('#Frm_Password').val(sha256(p));",hf).fakeValue==null);
        check("N analyze conflicting formula",RouterCore.analyzeScripts("sha256(Password+g_loginToken).toLowerCase();sha256(g_loginToken+Password).toUpperCase();",hf).formula==null);
        check("N ajax root token rejected",RouterCore.parseXmlToken("<ajax_response_xml_root>12345678</ajax_response_xml_root>").isEmpty());
        // start.ghtml alone, no form/marker => unknown, not success (via 307 case verdict already) 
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
        check("N hidden user field not overwritten",ub!=null&&ub.stream().anyMatch(ff->ff.name.equals("userId")&&ff.value.equals("keepme"))&&ub.stream().anyMatch(ff->ff.name.equals("Frm_Username")&&ff.value.equals("a")));
        RouterCore.CookieJar jar2=new RouterCore.CookieJar();
        jar2.store(List.of("OLD=1; Expires=Wed, 21 Oct 2015 07:28:00 GMT; Path=/","NEW=1; Expires=Fri, 01 Jan 2100 00:00:00 GMT; Path=/"),new URI("http://192.168.1.1/"));
        String ch=jar2.header(new URI("http://192.168.1.1/"));
        check("N cookie Expires RFC1123 parsed",ch.contains("NEW=1")&&!ch.contains("OLD=1"));
        final boolean[] wPosted={false};
        RouterCore.Transport w=(m,u,bb,ref,x,jar,sess2)->{ String pp=u.getPath();
          if(pp.equals("/"))return resp(200,"<script>var u='/t/logintoken_lua.lua';function go(){var Password=<redacted>");
          if(pp.equals("/t/logintoken_lua.lua"))return resp(200,"<r><g_loginToken>tok12345</g_loginToken></r>");
          if(pp.equals("/go")){wPosted[0]=true;return resp(200,"<html>Logout want unwanted dslx</html>");}
          return resp(200,"<html>Logout want unwanted</html>"); };
        RouterCore.resetGuardForTest(); check("N verdict want is not WAN",!RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,w).verdict.equals("login-ok"));
        StringBuilder many=new StringBuilder("<html><head>");
        for(int i=0;i<13;i++)many.append("<script src='/js/s").append(i).append(".js'></script>");
        many.append("</head><body><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form></body></html>");
        final boolean[] mPosted={false};
        RouterCore.Transport mt=(m,u,bb,ref,x,jar,sess2)->{ if(u.getPath().equals("/go"))mPosted[0]=true; return resp(200,u.getPath().equals("/")?many.toString():"var x=1;"); };
        RouterCore.resetGuardForTest(); check("N >12 scripts fail closed",RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,mt).verdict.equals("unknown-form")&&!mPosted[0]);
        RouterCore.Transport tt=(m,u,bb,ref,x,jar,sess2)->{ if(u.getPath().equals("/go"))mPosted[0]=true;
          if(u.getPath().equals("/"))return resp(200,"<script src='/js/a.js'></script><form method='post' action='/go'><input name='Frm_Username'><input type='password' name='FakePasPassword'><input type='hidden' name='Frm_Password'></form>");
          RouterCore.Resp rr=resp(200,"var u='/t/logintoken_lua.lua';"); rr.truncated=true; return rr; };
        RouterCore.resetGuardForTest(); mPosted[0]=false; check("N truncated script fail closed",RouterCore.connectTo(new URI("http://192.168.1.1/"),"a","secret",null,tt).verdict.equals("unknown-form")&&!mPosted[0]);
        System.out.println("MockRouterTest: "+passed+" passed, "+failed+" failed");
        if(failed>0)System.out.println(failures);
        System.exit(failed>0?1:0);
    }
}
