package com.ahmed.routerai;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Deep end-to-end test: the REAL RouterCore HTTP path against a real local
 * HTTP server serving the sanitised V3.5 fixture, plus adversarial cases.
 * No Transport injection: HttpURLConnection, sockets, redirects, timeouts.
 * Separate from the fast suite (~40s: the slow-scripts case is deliberate).
 * Run: bash tests/run-deep-tests.sh  (from a clean clone, no arguments). */
public class DeepTest {
    static int pass = 0, fail = 0;
    static final List<String> fails = new ArrayList<>();
    static void check(String n, boolean ok) { if (ok) pass++; else { fail++; fails.add(n); System.out.println("FAIL " + n); } }

    static String html, scripts;
    static volatile String lastPost = null;
    static final AtomicInteger requests = new AtomicInteger();
    static volatile int scriptStatus = 200;
    static volatile String tokenBody = "<root>9876543210</root>"; // any root, digits token shape
    static volatile long scriptDelayMs = 0;
    static volatile String successPage = "<html><body><a>Logout</a> DSL WAN</body></html>";
    static final java.util.List<String> navQueries = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    static volatile int postStatus = 200;
    static volatile String redirectTo = null;

    static volatile int scriptCount = 1;
    static String page() {
        // Strip every external script tag from the fixture (jquery src
        // quoting/path shapes vary); only the /js/s*.js tags added below
        // are fetched, so a fixture jquery path can never 404 and make
        // the script evidence "incomplete" before the POST.
        String body = html.replaceAll("(?is)<script\\b[^>]*\\bsrc\\s*=[^>]*>\\s*</script>", "");
        StringBuilder tags = new StringBuilder();
        for (int k = 0; k < scriptCount; k++) tags.append("<script src='/js/s").append(k).append(".js'></script>");
        int i = body.indexOf("</body>");
        if (i < 0) return body + tags;
        return body.substring(0, i) + tags + body.substring(i);
    }

    static void handle(HttpExchange x) throws IOException {
        requests.incrementAndGet();
        String path = x.getRequestURI().getPath();
        String method = x.getRequestMethod();
        if (redirectTo != null && path.equals("/")) {
            x.getResponseHeaders().add("Location", redirectTo);
            x.sendResponseHeaders(302, -1); x.close(); return;
        }
        if (path.equals("/") && method.equals("POST")) {
            lastPost = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            send(x, postStatus, successPage); return;
        }
        if (path.equals("/")) { send(x, 200, page()); return; }
        if (path.startsWith("/js/") || path.endsWith(".js")) {
            if (scriptDelayMs > 0) try { Thread.sleep(scriptDelayMs); } catch (InterruptedException ignored) {}
            send(x, scriptStatus, scripts); return;
        }
        if (path.contains("logintoken")) {
            x.getResponseHeaders().add("Location", "/token.xml");
            x.sendResponseHeaders(302, -1); x.close(); return;
        }
        if (path.equals("/token.xml")) { send(x, 200, tokenBody); return; }
        if (path.equals("/getpage.lua")) {
            String rq = x.getRequestURI().getRawQuery();
            navQueries.add(rq == null ? "" : rq);
            send(x, 200, "<html><head><title>Device List</title></head><body><table><tr><th>MAC</th></tr>"
                + "<tr><td>AA:BB:CC:DD:EE:FF</td></tr></table></body></html>");
            return;
        }
        send(x, 404, "no");
    }

    static void send(HttpExchange x, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "text/html; charset=UTF-8");
        x.sendResponseHeaders(code, b.length);
        try (OutputStream os = x.getResponseBody()) { os.write(b); }
    }

    static RouterCore.Result run(String user, String pass) throws Exception {
        RouterCore.resetGuardForTest();
        lastPost = null;
        return RouterCore.connectTo(new URI("http://127.0.0.1:" + PORT + "/"), user, pass, null, null);
    }

    static int PORT;
    static String joined(RouterCore.Result r) { return String.join(" | ", r.steps) + " || " + r.detail; }

    /** Fixtures are read relative to the repository root: walk up from the
     * working directory until tests/fixtures/ is found. Missing = hard
     * failure (exit 2), never a skip. */
    static Path repoRoot() {
        Path dir = Paths.get("").toAbsolutePath();
        for (Path p = dir; p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve("tests/fixtures"))) return p;
        }
        System.out.println("FIXTURE MISSING (fail, not skip): tests/fixtures/ not found from " + dir);
        System.exit(2);
        return dir; // unreachable
    }

    static String readFixture(Path root, String name) {
        Path f = root.resolve("tests/fixtures").resolve(name);
        if (!Files.isRegularFile(f)) {
            System.out.println("FIXTURE MISSING (fail, not skip): " + f);
            System.exit(2);
        }
        try {
            return new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("FIXTURE UNREADABLE (fail, not skip): " + f + " : " + e);
            System.exit(2);
            return ""; // unreachable
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = repoRoot();
        html = readFixture(root, "zte-zxhn-h168n-v3.5-login.html");
        scripts = readFixture(root, "zte-zxhn-h168n-v3.5-login-scripts.js");
        if (!html.contains("Frm_Username") || !scripts.contains("webSubmitForm")) {
            System.out.println("FIXTURE BROKEN"); System.exit(2);
        }
        HttpServer srv;
        try {
            srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            System.out.println("DEEP TEST SERVER FAILED to open a local port (fail, not skip): " + e);
            System.exit(2);
            return; // unreachable
        }
        srv.createContext("/", new HttpHandler() { public void handle(HttpExchange x) throws IOException { DeepTest.handle(x); } });
        java.util.concurrent.ExecutorService pool=java.util.concurrent.Executors.newFixedThreadPool(4);
        srv.setExecutor(pool);
        srv.start();
        PORT = srv.getAddress().getPort();
        final String PW = "p@ss word 42";

        // 1. happy path over real HTTP
        long t0 = System.currentTimeMillis();
        RouterCore.Result r = run("admin", PW);
        long dt = System.currentTimeMillis() - t0;
        check("E2E happy path login-ok", r.verdict.equals("login-ok"));
        check("E2E happy path actually POSTed", lastPost != null);
        if (lastPost != null) {
            check("E2E post carries the proven username field", lastPost.contains("Username=admin") || lastPost.contains("Frm_Username=admin"));
            String want = RouterCore.sha256Hex(PW + "9876543210");
            check("E2E post carries sha256(password+token)", lastPost.contains("Password=" + want) || lastPost.contains("Frm_Password=" + want));
            check("E2E post never carries the plaintext password", !lastPost.contains("p%40ss") && !lastPost.contains("p@ss"));
        }
        String joinedHappy = joined(r);
        check("SEC no password in steps/detail", !joinedHappy.contains(PW) && !joinedHappy.contains("p%40ss"));
        check("SEC no token value in steps/detail", !joinedHappy.contains("9876543210"));
        System.out.println("METRIC happy_path_ms=" + dt + " requests=" + requests.get() + " verdict=" + r.verdict);
        if (!r.verdict.equals("login-ok")) System.out.println("DIAG happy " + joined(r));

        // 1b. known token child wins over root text (new contract)
        tokenBody = "<root><g_loginToken>tok12345</g_loginToken></root>";
        r = run("admin", PW);
        check("E2E child token login-ok", r.verdict.equals("login-ok"));
        check("E2E child token POSTed with sha256(password+child)",
            lastPost != null && lastPost.contains("Password=" + RouterCore.sha256Hex(PW + "tok12345")));
        if (!r.verdict.equals("login-ok")) System.out.println("DIAG child-token " + joined(r));
        tokenBody = "<root>9876543210</root>";

        // 2. missing script -> fail closed, nothing sent
        scriptStatus = 404;
        r = run("admin", PW);
        check("EDGE missing script is unknown-form", r.verdict.equals("unknown-form"));
        check("EDGE missing script sends nothing", lastPost == null);
        scriptStatus = 200;

        // 3. wrong token body
        tokenBody = "<root>not a token!</root>"; // root text is not token-shaped
        r = run("admin", PW);
        check("EDGE wrong token is unknown-form", r.verdict.equals("unknown-form"));
        check("EDGE wrong token sends nothing", lastPost == null);
        tokenBody = "<root>9876543210</root>";

        // 4. success page carries a change-password form (D3 regression)
        successPage = "<html><body><a>Logout</a> DSL WAN<form method='post' action='/acc'><input type='password' name='newPass'></form></body></html>";
        r = run("admin", PW);
        check("D3 success page with password form is login-ok", r.verdict.equals("login-ok"));
        if (!r.verdict.equals("login-ok")) System.out.println("DIAG D3 " + joined(r));

        // 5. login form inside an iframe on the "success" page
        successPage = "<html><body><a>Logout</a> DSL WAN<iframe src='/login/index.ghtml'></iframe></body></html>";
        r = run("admin", PW);
        check("D3 iframe login form never claims success", !r.verdict.equals("login-ok"));

        // 5b. the one allowed navigation endpoint, over real HTTP: the
        //     query is actually sent, the page is fetched, and a
        //     denylisted nextPage is never requested.
        navQueries.clear();
        successPage = "<html><body><a>Logout</a> DSL WAN"
            + "<a href='/getpage.lua?pid=2000&nextpage=Devices.lp'>Devices</a>"
            + "<a href='/getpage.lua?nextPage=factory_reset.lp'>Reset</a>"
            + "<a href='/status?x=1'>status</a></body></html>";
        r = run("admin", PW);
        check("NAV real HTTP login-ok with a nav link", r.verdict.equals("login-ok"));
        check("NAV query really reached the server", navQueries.toString().contains("pid=2000&nextpage=Devices.lp"));
        check("NAV denylisted nextPage never requested", !navQueries.toString().contains("factory_reset.lp"));
        String navPost = r.postLoginJson == null ? "" : r.postLoginJson;
        check("NAV report records the endpoint, params and nextPage",
            navPost.contains("\"navAllowed\":{\"endpoint\":\"getpage.lua\",\"params\":[\"pid\",\"nextpage\"]")
            && navPost.contains("\"nextPage\":\"Devices.lp\"")
            && navPost.contains("\"pagesFetched\":2"));
        check("NAV keeps other query paths as name-only evidence",
            navPost.contains("\"queryCandidates\":") && navPost.contains("/status?x"));
        successPage = "<html><body><a>Logout</a> DSL WAN</body></html>";

        // 6. redirect to another host -> rejected, nothing sent
        successPage = "<html><body><a>Logout</a> DSL WAN</body></html>";
        redirectTo = "http://192.168.1.99/evil";
        r = run("admin", PW);
        check("EDGE foreign redirect is rejected", r.verdict.equals("rejected"));
        check("EDGE foreign redirect sends nothing", lastPost == null);
        redirectTo = null;

        // 7. malformed HTML (unclosed form, broken attrs)
        String good = html;
        html = "<html><body><form method='post' action=''><input name='Frm_Username'><input name='somethingelse'></form></body></html>";
        r = run("admin", PW);
        check("EDGE malformed html fails closed", !r.verdict.equals("login-ok") && lastPost == null);
        html = good;

        // 8. slow scripts: budget must not be reported as unreachable, and the
        //    user must get a message that names what happened.
        scriptCount = 12; scriptDelayMs = 3000;
        long s0 = System.currentTimeMillis();
        r = run("admin", PW);
        long slowMs = System.currentTimeMillis() - s0;
        check("BUDGET slow scripts never report unreachable", !r.verdict.equals("unreachable"));
        check("BUDGET slow scripts finish inside the deadline", slowMs < 60000);
        System.out.println("METRIC slow_scripts_ms=" + slowMs + " verdict=" + r.verdict + " posted=" + (lastPost != null) + " requests=" + requests.get());
        System.out.println("BUDGET message=" + r.detail);
        scriptDelayMs = 0; scriptCount = 1;

srv.stop(0); pool.shutdownNow(); // non-daemon pool otherwise keeps JVM alive ~60s
        System.out.println("DeepTest: " + pass + " passed, " + fail + " failed");
        if (fail > 0) { System.out.println("FAILURES: " + fails); System.exit(1); }
        System.exit(0);
    }
}
