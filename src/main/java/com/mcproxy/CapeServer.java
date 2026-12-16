package com.mcproxy;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 本地 OptiFine 披风服务。
 *
 * OptiFine 取披风只有一个地址：http://s.optifine.net/capes/&lt;玩家名&gt;.png，
 * 明文 HTTP、不校验账号有没有披风 —— 拿到 200 就显示，404 就不显示。
 *
 * 把 s.optifine.net 在 hosts 里指到 127.0.0.1 之后：
 *  - 玩家名在 capes/ 目录里有同名 PNG  → 返回本地这张（就是你自己的假披风）
 *  - 目录里没有的名字                → 原样转发给真实的 s.optifine.net
 *
 * 第二条很关键：hosts 是全局劫持，如果不转发，别人的真 OptiFine 披风会一起变成 404。
 * 转发时必须自己查 DNS，因为系统解析已经读到 hosts，会指回本机形成死循环。
 *
 * 不用 com.sun HttpServer：它会把响应头名规范化成 "Content-length"（小写 l），
 * 而 OptiFine 的 HttpPipelineReceiver 是按 "Content-Length" 大小写敏感查找的，
 * 找不到就认为没有包体，披风加载直接失败、回退成原版 Mojang 披风。
 * 所以这里用原始 ServerSocket 手写响应，保证头名大小写完全符合 OptiFine 预期。
 */
public final class CapeServer {

    private static final String REAL_HOST = "s.optifine.net";
    /** Badlion 客户端不用 s.optifine.net，而是走它自己的 HTTPS 转发服务拿 OptiFine 披风 */
    private static final String BADLION_FORWARD_HOST = "forward-of.badlion.net";
    private static final String KEYSTORE_FILE = "cape-https.p12";
    private static final String KEYSTORE_PASS = "changeit";
    private static final int HTTPS_PORT = 443;
    private static final String[] DNS_SERVERS = {
            "8.8.8.8", "1.1.1.1", "223.5.5.5", "119.29.29.29"
    };
    private static final int UPSTREAM_TIMEOUT_MS = 8000;
    private static final int MAX_REQUEST_BYTES = 8192;
    private static final byte[] CRLF2 = "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

    private final Path dir;
    /** 真实服务器返回的图缓存：名字 → {字节, 过期时间}；避免每次进服都重新拉一遍 */
    private final Map<String, Cached> upstreamCache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Cached> e) {
            return size() > 256;
        }
    };

    private static final class Cached {
        final byte[] data;
        final long expires;

        Cached(byte[] data, long expires) {
            this.data = data;
            this.expires = expires;
        }
    }

    private CapeServer(Path dir) {
        this.dir = dir;
    }

    /** 启动失败不致命：只是没有假披风，代理照常工作。 */
    public static ServerSocket start(Config cfg) {
        if (cfg.cape == null || !cfg.cape.enabled) return null;

        Path dir = Path.of(cfg.cape.dir == null || cfg.cape.dir.isBlank() ? "capes" : cfg.cape.dir);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            System.out.println("[cape] 创建目录失败 " + dir.toAbsolutePath() + ": " + e);
            return null;
        }

        int port = cfg.cape.port <= 0 ? 80 : cfg.cape.port;
        CapeServer handler = new CapeServer(dir);
        try {
            // 只绑本机回环：hosts 指向的就是 127.0.0.1，没必要对局域网开放
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 16);
            ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "cape-http");
                t.setDaemon(true);
                return t;
            });
            Thread acceptor = new Thread(() -> {
                while (!ss.isClosed()) {
                    try {
                        Socket s = ss.accept();
                        pool.execute(() -> handler.serve(s));
                    } catch (IOException e) {
                        if (ss.isClosed()) break;
                    } catch (java.util.concurrent.RejectedExecutionException ignore) {
                        // 正在退出
                    }
                }
            }, "cape-accept");
            acceptor.setDaemon(true);
            acceptor.start();

            startBadlionHttps(handler, pool);
            System.out.println("[cape] 披风服务已启动: http://127.0.0.1:" + port + "/capes/<玩家名>.png");
            System.out.println("[cape] 图片目录: " + dir.toAbsolutePath());
            System.out.println("[cape] capes 里有的名字用本地图，其余转发给 " + REAL_HOST);
            if (hostsHasOptifine()) {
                System.out.println("[cape] hosts 已配置: " + REAL_HOST + " -> 127.0.0.1");
            } else {
                System.out.println("[cape] 还需要在 hosts 加一行: 127.0.0.1 " + REAL_HOST);
            }
            return ss;
        } catch (Exception e) {
            System.out.println("[cape] 启动失败（" + e.getClass().getSimpleName() + ": " + e.getMessage() + "）");
            if (port < 1024) {
                System.out.println("[cape] " + port + " 端口要么需要管理员权限，要么被别的程序占用了；"
                        + "用管理员身份运行代理即可");
            }
            return null;
        }
    }

    /** hosts 里是否已有 s.optifine.net 的条目（只用于启动日志提示）。 */
    private static boolean hostsHasOptifine() {
        return hostsHas(REAL_HOST);
    }

    private static boolean hostsHas(String hostName) {
        try {
            Path hosts = Path.of(System.getenv().getOrDefault("SystemRoot", "C:\\Windows"),
                    "System32", "drivers", "etc", "hosts");
            for (String line : Files.readAllLines(hosts, StandardCharsets.UTF_8)) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                String[] parts = s.split("\\s+");
                for (int i = 1; i < parts.length; i++) {
                    if (parts[i].equalsIgnoreCase(hostName)) return true;
                }
            }
        } catch (Exception ignore) {
            // 读不到就按未配置提示
        }
        return false;
    }

    /**
     * 劫持 Badlion 的 OptiFine 披风转发服务：forward-of.badlion.net:443（HTTPS）。
     * 需要 cape-https.p12（证书 CN/SAN=forward-of.badlion.net）并把证书导入 Badlion JRE 的 cacerts。
     * 本地 capes/ 有的名字返回本地图；没有的原样转发真实 forward-of.badlion.net。
     */
    private static void startBadlionHttps(CapeServer handler, ExecutorService pool) {
        Path ksFile = Path.of(KEYSTORE_FILE);
        try {
            java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
            if (Files.isRegularFile(ksFile)) {
                try (FileInputStream fis = new FileInputStream(ksFile.toFile())) {
                    ks.load(fis, KEYSTORE_PASS.toCharArray());
                }
            } else {
                // 证书已内置进 jar（src/main/resources/cape-https.p12），不用外部文件
                try (InputStream in = CapeServer.class.getResourceAsStream("/cape-https.p12")) {
                    if (in == null) {
                        return;
                    }
                    ks.load(in, KEYSTORE_PASS.toCharArray());
                }
            }
            ensureBadlionTrust(ks);
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, KEYSTORE_PASS.toCharArray());
            SSLContext sslCtx = SSLContext.getInstance("TLS");
            sslCtx.init(kmf.getKeyManagers(), null, null);
            SSLContext upCtx = SSLContext.getInstance("TLS");
            upCtx.init(null, null, null);   // 默认信任公共 CA，用于转发真实 badlion 服务器

            SSLServerSocket ss = (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), HTTPS_PORT), 16);
            Thread t = new Thread(() -> {
                while (!ss.isClosed()) {
                    try {
                        SSLSocket s = (SSLSocket) ss.accept();
                        pool.execute(() -> handler.serveHttps(s, upCtx));
                    } catch (IOException e) {
                        if (ss.isClosed()) break;
                    } catch (java.util.concurrent.RejectedExecutionException ignore) {
                    }
                }
            }, "cape-https-accept");
            t.setDaemon(true);
            t.start();
            System.out.println("[cape] Badlion 披风劫持已启动: https://" + BADLION_FORWARD_HOST + "/...");
            if (hostsHas(BADLION_FORWARD_HOST)) {
                System.out.println("[cape] hosts 已配置: " + BADLION_FORWARD_HOST + " -> 127.0.0.1");
            } else {
                System.out.println("[cape] 还需要在 hosts 加一行: 127.0.0.1 " + BADLION_FORWARD_HOST);
            }
        } catch (Exception e) {
            System.out.println("[cape] Badlion 劫持启动失败（" + e.getClass().getSimpleName() + ": " + e.getMessage() + "）");
        }
    }

    /**
     * 自动检测并准备 Badlion 的信任环境：
     * 1) 程序目录下没有 badlion-truststore.jks（或里面没我们的证书）→ 用 Badlion JRE 的 cacerts（找不到就用当前 JRE 的）
     *    加上内置证书，重新生成一份；
     * 2) 用户环境变量 JAVA_TOOL_OPTIONS 里没有指向这份 truststore → 用 setx 追加。
     * 这样证书完全内置在 jar 里，换机器/首次运行都不用手动配证书。
     */
    private static void ensureBadlionTrust(java.security.KeyStore serverKs) {
        try {
            java.security.cert.Certificate cert = serverKs.getCertificate("badlion-of");
            if (cert == null) return;
            String appdata = System.getenv("APPDATA");
            if (appdata == null || !Files.isDirectory(Path.of(appdata, "Badlion Client"))) {
                return;   // 没装 Badlion：不需要 truststore 和环境变量
            }
            Path ts = Path.of("badlion-truststore.jks").toAbsolutePath();
            boolean needWrite = true;
            if (Files.isRegularFile(ts)) {
                try (InputStream in = Files.newInputStream(ts)) {
                    java.security.KeyStore cur = java.security.KeyStore.getInstance("JKS");
                    cur.load(in, KEYSTORE_PASS.toCharArray());
                    if (cur.containsAlias("badlion-of-local")) needWrite = false;
                } catch (Exception ignore) {
                    needWrite = true;
                }
            }
            if (needWrite) {
                Path base = null;
                if (appdata != null) {
                    Path p = Path.of(appdata, "Badlion Client", "Data", "jdk-17.0.13-jre", "lib", "security", "cacerts");
                    if (Files.isRegularFile(p)) base = p;
                }
                if (base == null) {
                    Path p = Path.of(System.getProperty("java.home"), "lib", "security", "cacerts");
                    if (Files.isRegularFile(p)) base = p;
                }
                java.security.KeyStore out = java.security.KeyStore.getInstance("JKS");
                out.load(null, KEYSTORE_PASS.toCharArray());
                if (base != null) {
                    try (InputStream in = Files.newInputStream(base)) {
                        java.security.KeyStore tmp = java.security.KeyStore.getInstance("JKS");
                        tmp.load(in, KEYSTORE_PASS.toCharArray());
                        java.util.Enumeration<String> en = tmp.aliases();
                        while (en.hasMoreElements()) {
                            String a = en.nextElement();
                            if (tmp.isCertificateEntry(a)) {
                                out.setCertificateEntry(a, tmp.getCertificate(a));
                            }
                        }
                    } catch (Exception e) {
                    }
                }
                out.setCertificateEntry("badlion-of-local", cert);
                try (OutputStream os = Files.newOutputStream(ts)) {
                    out.store(os, KEYSTORE_PASS.toCharArray());
                }
                System.out.println("[cape] 已自动生成信任库: " + ts);
            }
            String need = "-Djavax.net.ssl.trustStore=\"" + ts + "\" -Djavax.net.ssl.trustStorePassword=" + KEYSTORE_PASS;
            String cur = queryUserEnv("JAVA_TOOL_OPTIONS");
            if (cur == null || !cur.contains(ts.toString())) {
                String newVal = (cur == null || cur.isBlank()) ? need : (cur.trim() + " " + need);
                Process p = new ProcessBuilder("setx", "JAVA_TOOL_OPTIONS", newVal).redirectErrorStream(true).start();
                p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                System.out.println("[cape] 已自动设置用户环境变量 JAVA_TOOL_OPTIONS（重启 Badlion 启动器后生效）");
            }
        } catch (Exception e) {
        }
    }

    private static String queryUserEnv(String name) {
        try {
            Process p = new ProcessBuilder("reg", "query", "HKCU\\Environment", "/v", name)
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            for (String line : out.split("\r?\n")) {
                String s = line.trim();
                if (s.startsWith(name)) {
                    String[] parts = s.split("\\s{2,}");
                    if (parts.length >= 3) return parts[parts.length - 1].trim();
                }
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    private void serveHttps(SSLSocket sock, SSLContext upCtx) {
        try (SSLSocket s = sock) {
            s.setSoTimeout(5000);
            s.startHandshake();
            String head = readHead(s.getInputStream());
            if (head == null) return;
            String requestLine = head.split("\r\n", 2)[0];
            String[] req = requestLine.split(" ");
            if (req.length < 2) return;
            String method = req[0];
            String target = req[1];
            String path = target;
            int scheme = path.indexOf("://");
            if (scheme >= 0) {
                int slash = path.indexOf('/', scheme + 3);
                path = slash >= 0 ? path.substring(slash) : "/";
            }
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            int slash = path.lastIndexOf('/');
            String raw = slash >= 0 ? path.substring(slash + 1) : path;
            if (raw.toLowerCase(Locale.ROOT).endsWith(".png")) raw = raw.substring(0, raw.length() - 4);
            String name = "";
            try {
                name = URLDecoder.decode(raw, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignore) {
            }
            if (isValidPlayerName(name)) {
                byte[] local = readLocal(name);
                if (local != null) {
                    reply(s.getOutputStream(), method, 200, "OK", "image/png", local);
                    return;
                }
            }
            byte[] rawResp = forwardBadlion(upCtx, method, target);
            if (rawResp == null) {
                reply(s.getOutputStream(), method, 404, "Not Found",
                        "text/plain; charset=utf-8", "no cape".getBytes(StandardCharsets.UTF_8));
                return;
            }
            s.getOutputStream().write(rawResp);
            s.getOutputStream().flush();
        } catch (Exception e) {
        }
    }

    /** 把请求原样转发给真实 forward-of.badlion.net:443（自己查 DNS 绕开 hosts），返回原始响应字节。 */
    private static byte[] forwardBadlion(SSLContext upCtx, String method, String target) {
        InetAddress ip = resolveBypassHosts(BADLION_FORWARD_HOST);
        if (ip == null) return null;
        try (SSLSocket up = (SSLSocket) upCtx.getSocketFactory().createSocket()) {
            up.setSoTimeout(UPSTREAM_TIMEOUT_MS);
            up.connect(new InetSocketAddress(ip, 443), UPSTREAM_TIMEOUT_MS);
            SSLParameters params = up.getSSLParameters();
            params.setServerNames(java.util.List.of(new SNIHostName(BADLION_FORWARD_HOST)));
            up.setSSLParameters(params);
            up.startHandshake();
            String req = method + " " + target + " HTTP/1.1\r\n"
                    + "Host: " + BADLION_FORWARD_HOST + "\r\n"
                    + "User-Agent: HypixelTranslate-Proxy\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream os = up.getOutputStream();
            os.write(req.getBytes(StandardCharsets.ISO_8859_1));
            os.flush();
            InputStream in = up.getInputStream();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                all.write(buf, 0, n);
                if (all.size() > 1024 * 1024) break;
            }
            return all.size() == 0 ? null : all.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[1024];
        int headerEnd = -1;
        while (buf.size() < MAX_REQUEST_BYTES && headerEnd < 0) {
            int n = in.read(tmp);
            if (n < 0) break;
            buf.write(tmp, 0, n);
            headerEnd = indexOf(buf.toByteArray(), CRLF2, 0);
        }
        if (headerEnd < 0) return null;
        byte[] data = buf.toByteArray();
        return new String(data, 0, headerEnd, StandardCharsets.ISO_8859_1);
    }

    // ------------------------------------------------------------ HTTP 处理

    private void serve(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(5000);
            InputStream in = s.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[1024];
            int headerEnd = -1;
            while (buf.size() < MAX_REQUEST_BYTES && headerEnd < 0) {
                int n = in.read(tmp);
                if (n < 0) break;
                buf.write(tmp, 0, n);
                headerEnd = indexOf(buf.toByteArray(), CRLF2, 0);
            }
            if (headerEnd < 0) return;

            byte[] data = buf.toByteArray();
            String head = new String(data, 0, headerEnd, StandardCharsets.ISO_8859_1);
            String requestLine = head.split("\r\n", 2)[0];
            String[] req = requestLine.split(" ");
            if (req.length < 2) return;
            String method = req[0];
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                reply(s.getOutputStream(), method, 405, "Method Not Allowed",
                        "text/plain; charset=utf-8", "method not allowed".getBytes(StandardCharsets.UTF_8));
                return;
            }

            String path = req[1];
            int scheme = path.indexOf("://");
            if (scheme >= 0) {                       // 兼容 absolute-form（被当 HTTP 代理用时）
                int slash = path.indexOf('/', scheme + 3);
                path = slash >= 0 ? path.substring(slash) : "/";
            }
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            if (!path.startsWith("/capes/")) {
                reply(s.getOutputStream(), method, 404, "Not Found",
                        "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String raw = path.substring("/capes/".length());
            if (raw.toLowerCase(Locale.ROOT).endsWith(".png")) {
                raw = raw.substring(0, raw.length() - 4);
            }
            String name;
            try {
                name = URLDecoder.decode(raw, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                name = "";
            }

            // 玩家名只可能是 1~16 位字母数字下划线；其余一律拒绝。
            // 顺带挡掉路径穿越、CRLF 注入和 "+" 被解成空格之类的问题。
            if (!isValidPlayerName(name)) {
                reply(s.getOutputStream(), method, 404, "Not Found",
                        "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
                return;
            }

            // 1) 本地有这张图 → 直接给（这就是"只替换这一个"）
            byte[] local = readLocal(name);
            if (local != null) {
                reply(s.getOutputStream(), method, 200, "OK", "image/png", local);
                return;
            }

            // 2) 本地没有 → 原样问真实服务器，别人的披风照常显示
            byte[] remote = fetchUpstream(name);
            if (remote == null) {
                reply(s.getOutputStream(), method, 404, "Not Found",
                        "text/plain; charset=utf-8", "no cape".getBytes(StandardCharsets.UTF_8));
                return;
            }
            reply(s.getOutputStream(), method, 200, "OK", "image/png", remote);
        } catch (Exception e) {
            // 连接异常/客户端提前断开：忽略即可
        }
    }

    /** 手写响应，头名大小写必须精确（OptiFine 的 HttpPipelineReceiver 大小写敏感）。 */
    private static void reply(OutputStream out, String method, int code, String reason,
                              String type, byte[] body) throws IOException {
        String headers = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        if (!"HEAD".equalsIgnoreCase(method)) out.write(body);
        out.flush();
    }

    /** Minecraft 玩家名规则：1~16 位 ASCII 字母、数字、下划线。 */
    private static boolean isValidPlayerName(String name) {
        if (name == null || name.isEmpty() || name.length() > 16) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    /** 精确名优先，其次忽略大小写；文件名必须以 .png 结尾。 */
    private byte[] readLocal(String name) {
        try {
            Path exact = dir.resolve(name + ".png");
            if (Files.isRegularFile(exact)) return Files.readAllBytes(exact);
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.png")) {
                for (Path p : ds) {
                    String fn = p.getFileName().toString();
                    if (fn.length() >= 4 && fn.substring(0, fn.length() - 4).equalsIgnoreCase(name)) {
                        return Files.readAllBytes(p);
                    }
                }
            }
        } catch (IOException ignore) {
            // 读不到就是没有
        }
        return null;
    }

    // ------------------------------------------------------------ 转发真实服务器

    private byte[] fetchUpstream(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        synchronized (upstreamCache) {
            Cached c = upstreamCache.get(key);
            if (c != null && c.expires > System.currentTimeMillis()) return c.data;
        }
        byte[] data = download(name);
        long ttl = data != null ? 10 * 60 * 1000L : 60 * 1000L;   // 没披风的也短暂记一下，别每次都打上游
        synchronized (upstreamCache) {
            upstreamCache.put(key, new Cached(data, System.currentTimeMillis() + ttl));
        }
        return data;
    }

    private byte[] download(String name) {
        InetAddress ip = resolveBypassHosts(REAL_HOST);
        if (ip == null) return null;

        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, 80), UPSTREAM_TIMEOUT_MS);
            s.setSoTimeout(UPSTREAM_TIMEOUT_MS);

            String req = "GET /capes/" + name + ".png HTTP/1.1\r\n"
                    + "Host: " + REAL_HOST + "\r\n"
                    + "User-Agent: HypixelTranslate-Proxy\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream os = s.getOutputStream();
            os.write(req.getBytes(StandardCharsets.ISO_8859_1));
            os.flush();

            ByteArrayOutputStream all = new ByteArrayOutputStream();
            InputStream in = s.getInputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                all.write(buf, 0, n);
                if (all.size() > 512 * 1024) break;   // 披风图就这么点，防呆
            }
            return parseHttpBody(all.toByteArray());
        } catch (Exception e) {
            return null;
        }
    }

    /** 极简 HTTP 响应解析：只处理 Content-Length 和 chunked 两种，够用。 */
    private static byte[] parseHttpBody(byte[] resp) {
        if (resp == null || resp.length < 12) return null;
        int headEnd = indexOf(resp, CRLF2, 0);
        if (headEnd < 0) return null;
        String head = new String(resp, 0, headEnd, StandardCharsets.ISO_8859_1);

        int sp = head.indexOf(' ');
        if (sp < 0) return null;
        int status;
        try {
            status = Integer.parseInt(head.substring(sp + 1, sp + 4));
        } catch (Exception e) {
            return null;
        }
        if (status != 200) return null;

        int bodyStart = headEnd + 4;
        String lower = head.toLowerCase(Locale.ROOT);
        if (lower.contains("transfer-encoding: chunked")) {
            return dechunk(resp, bodyStart);
        }
        int len = -1;
        int idx = lower.indexOf("content-length:");
        if (idx >= 0) {
            int end = lower.indexOf('\r', idx);
            try {
                len = Integer.parseInt(lower.substring(idx + 15, end).trim());
            } catch (Exception ignore) {
                len = -1;
            }
        }
        int available = resp.length - bodyStart;
        int take = len >= 0 ? Math.min(len, available) : available;
        if (take <= 0) return null;
        byte[] out = new byte[take];
        System.arraycopy(resp, bodyStart, out, 0, take);
        return out;
    }

    private static byte[] dechunk(byte[] data, int start) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = start;
        while (i < data.length) {
            int lineEnd = indexOf(data, "\r\n".getBytes(StandardCharsets.ISO_8859_1), i);
            if (lineEnd < 0) break;
            String sizeLine = new String(data, i, lineEnd - i, StandardCharsets.ISO_8859_1).trim();
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            int size;
            try {
                size = Integer.parseInt(sizeLine, 16);
            } catch (Exception e) {
                break;
            }
            if (size == 0) break;
            int from = lineEnd + 2;
            int to = Math.min(from + size, data.length);
            if (to <= from) break;
            out.write(data, from, to - from);
            i = to + 2;
        }
        return out.size() == 0 ? null : out.toByteArray();
    }

    private static int indexOf(byte[] data, byte[] pat, int from) {
        outer:
        for (int i = from; i <= data.length - pat.length; i++) {
            for (int j = 0; j < pat.length; j++) {
                if (data[i + j] != pat[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /**
     * 自己查 DNS，绕开 hosts。
     * 系统解析已经被 hosts 指到 127.0.0.1，直接 InetAddress.getByName 会连回自己。
     */
    private static InetAddress resolveBypassHosts(String host) {
        for (String dns : DNS_SERVERS) {
            try {
                InetAddress ip = queryA(host, dns);
                if (ip != null) return ip;
            } catch (Exception ignore) {
                // 换下一个 DNS
            }
        }
        return null;
    }

    private static InetAddress queryA(String host, String dnsServer) throws Exception {
        Random rnd = new Random();
        int id = rnd.nextInt(0xFFFF);

        ByteArrayOutputStream q = new ByteArrayOutputStream();
        q.write((id >> 8) & 0xFF);
        q.write(id & 0xFF);
        q.write(0x01);   // RD
        q.write(0x00);
        q.write(0x00); q.write(0x01);   // QDCOUNT
        q.write(0x00); q.write(0x00);   // ANCOUNT
        q.write(0x00); q.write(0x00);   // NSCOUNT
        q.write(0x00); q.write(0x00);   // ARCOUNT
        for (String part : host.split("\\.")) {
            byte[] b = part.getBytes(StandardCharsets.ISO_8859_1);
            q.write(b.length);
            q.write(b);
        }
        q.write(0);
        q.write(0x00); q.write(0x01);   // QTYPE A
        q.write(0x00); q.write(0x01);   // QCLASS IN

        byte[] packet = q.toByteArray();
        try (DatagramSocket sock = new DatagramSocket()) {
            sock.setSoTimeout(2500);
            sock.send(new DatagramPacket(packet, packet.length,
                    InetAddress.getByName(dnsServer), 53));

            byte[] resp = new byte[1500];
            DatagramPacket in = new DatagramPacket(resp, resp.length);
            sock.receive(in);

            byte[] r = in.getData();
            int len = in.getLength();
            if (len < 12) return null;
            int respId = ((r[0] & 0xFF) << 8) | (r[1] & 0xFF);
            if (respId != id || (r[2] & 0x80) == 0) return null;   // 事务 ID 不匹配 / 不是响应包
            int ancount = ((r[6] & 0xFF) << 8) | (r[7] & 0xFF);
            if (ancount <= 0) return null;

            int i = 12;
            // 跳过问题段
            while (i < len && r[i] != 0) {
                if ((r[i] & 0xC0) == 0xC0) { i += 2; break; }
                i += (r[i] & 0xFF) + 1;
            }
            if (i < len && r[i] == 0) i++;
            i += 4;

            for (int k = 0; k < ancount && i + 12 <= len; k++) {
                if ((r[i] & 0xC0) == 0xC0) {
                    i += 2;
                } else {
                    while (i < len && r[i] != 0) {
                        if ((r[i] & 0xC0) == 0xC0) { i += 2; break; }
                        i += (r[i] & 0xFF) + 1;
                    }
                    i++;
                }
                if (i + 10 > len) break;
                int type = ((r[i] & 0xFF) << 8) | (r[i + 1] & 0xFF);
                int rdlen = ((r[i + 8] & 0xFF) << 8) | (r[i + 9] & 0xFF);
                int rdStart = i + 10;
                if (type == 1 && rdlen == 4 && rdStart + 4 <= len) {
                    byte[] addr = {r[rdStart], r[rdStart + 1], r[rdStart + 2], r[rdStart + 3]};
                    return InetAddress.getByAddress(addr);
                }
                i = rdStart + rdlen;
            }
        }
        return null;
    }
}
