package io.github.lwjlw.bilibtr.proxy;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import io.github.lwjlw.bilibtr.recon.Recon;

/**
 * 到 CDN 的**连接池（keep-alive 复用）**。
 *
 * ## 为什么需要（实测定位）
 * 之前每个客户端请求都新建一条到 CDN 的连接，于是：
 * - **每请求首字节 TTFB 中位 340ms** ≈ 一次 TCP 握手 + 一次请求往返；
 * - 每请求总耗时中位 **761ms**；起播因此比直连慢 ~900ms。
 * 而播放器**直连时是复用一条连接的**（只付一次握手）。这个类就是把复利补回来。
 *
 * ## 复用的硬前提（错一条就会串数据/串响应）
 * 1. **必须按 `Content-Length` 精确读完 body 才能归还** —— 不能读到 EOF（会阻塞），
 *    也不能少读（残余字节会被当成下一个响应的开头）；
 * 2. 上游回 `Connection: close`、或用 `Transfer-Encoding: chunked`、
 *    或没有 `Content-Length` → **一律不可复用**，直接关掉；
 * 3. 空闲超过 {@link #IDLE_TIMEOUT_MS} 的连接丢掉（服务端可能已单方面关闭）；
 * 4. 复用时若写/读失败，调用方要能**重试一次新连接**（上层已有重试）。
 */
public final class UpstreamPool {

    private static final int MAX_IDLE_PER_HOST = 4;
    /** 空闲上限。**必须短于服务端的 keep-alive 超时**（否则攥着一条已被对端关掉的连接）。 */
    private static final long IDLE_TIMEOUT_MS = 8_000L;

    /** 一条到上游的 HTTP/1.1 连接（含已包装的流）。 */
    public static final class Conn {
        public Socket sock;
        public BufferedInputStream in;
        public OutputStream out;
        public String host;
        public int port;
        /** 这条连接是否跑在 TLS 上（2026-12-01 加：B站 开始给 https 媒体地址）。 */
        public boolean tls;
        /** 本响应结束后是否允许复用（由响应头决定）。 */
        public boolean reusable;
        /** 是否是从池里拿到的（用于日志统计）。 */
        public boolean reused;
        long idleSince;

        public void close() {
            try {
                if (sock != null) sock.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final Map<String, Deque<Conn>> IDLE = new ConcurrentHashMap<>();

    private UpstreamPool() {
    }

    private static String key(String host, int port, boolean tls) {
        return host + ":" + port + (tls ? "/tls" : "");
    }

    /** 拿一条连接：优先复用，没有就新建（明文）。 */
    public static Conn acquire(String host, int port, int connectTimeoutMs, int soTimeoutMs)
            throws IOException {
        return acquire(host, port, connectTimeoutMs, soTimeoutMs, false);
    }

    /**
     * 拿一条连接：优先复用，没有就新建。
     *
     * @param tls true = 先做 TLS 握手再用（https 上游）。
     *
     * ## 为什么要加 TLS（2026-12-01 的实际故障）
     * B站 开始返回 `https://` 的媒体地址。本类原来只会**裸 Socket 发明文 HTTP**，
     * `https` 仅把端口换成 443 —— 明文发到 TLS 端口上，服务器要么直接 RST
     * （Java 报 `Software caused connection abort`），要么不响应（`Read timed out`），
     * 结果是**所有 https 流 0 字节**。现在按 scheme 包一层 `SSLSocket`。
     */
    public static Conn acquire(String host, int port, int connectTimeoutMs, int soTimeoutMs,
                               boolean tls) throws IOException {
        Deque<Conn> dq = IDLE.get(key(host, port, tls));
        if (dq != null) {
            for (Conn c = dq.pollFirst(); c != null; c = dq.pollFirst()) {
                if (System.currentTimeMillis() - c.idleSince > IDLE_TIMEOUT_MS
                        || c.sock.isClosed() || !c.sock.isConnected()) {
                    c.close();
                    continue;
                }
                if (!isAlive(c)) {
                    c.close();
                    continue;
                }
                try {
                    c.sock.setSoTimeout(soTimeoutMs);
                } catch (Throwable ignored) {
                }
                c.reused = true;
                c.reusable = true;
                return c;
            }
        }
        Conn c = new Conn();
        c.host = host;
        c.port = port;
        c.tls = tls;
        // ★ 地址逐个尝试、**IPv4 优先**（2026-12-03）。
        //   以前用 `new InetSocketAddress(host, port)` → 只取 DNS 的第一个地址；
        //   CDN 常常同时有 AAAA，某些网络（校园网/部分移动网络）IPv6 不通 →
        //   连接一直等到超时，表现为"视频卡住/0 字节"。逐个试 + IPv4 优先能绕开。
        Socket raw = connectAny(host, port, connectTimeoutMs);
        raw.setSoTimeout(soTimeoutMs);
        Socket s = raw;
        if (tls) {
            // 只做证书链校验，**不做主机名校验**：B站 的 CDN 大量走 CNAME
            //（例如 ...bilivideo.com → ...kunluncan.com），强制主机名匹配容易误杀。
            // 注意 `SSLSocketFactory.getDefault()` 的静态返回类型是 `SocketFactory`，
            // 必须强转才能用 `createSocket(Socket,String,int,boolean)` 这个重载。
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) f.createSocket(raw, host, port, true);
            ssl.setUseClientMode(true);
            try {
                ssl.setSoTimeout(soTimeoutMs);
            } catch (Throwable ignored) {
            }
            ssl.startHandshake();
            s = ssl;
        }
        c.sock = s;
        c.in = new BufferedInputStream(s.getInputStream(), 16384);
        c.out = s.getOutputStream();
        c.reused = false;
        return c;
    }

    /**
     * 解析全部地址、**IPv4 优先**、逐个尝试直到连上（总耗时不超过 connectTimeoutMs）。
     *
     * 为什么要这么做：`new InetSocketAddress(host, port)` 只会用解析结果里的**第一个**地址。
     * CDN 往往同时有 AAAA 记录，而校园网/部分移动网络的 IPv6 实际不通 ——
     * 一旦先拿到 IPv6，就会一直等到连接超时（表现为"卡住 / 0 字节"）。
     */
    private static Socket connectAny(String host, int port, int connectTimeoutMs) throws IOException {
        InetAddress[] all = InetAddress.getAllByName(host);
        List<InetAddress> ordered = new ArrayList<>(all.length);
        for (InetAddress a : all) {
            if (a instanceof Inet4Address) ordered.add(a);
        }
        for (InetAddress a : all) {
            if (!(a instanceof Inet4Address)) ordered.add(a);
        }
        long deadline = System.currentTimeMillis() + Math.max(1, connectTimeoutMs);
        IOException last = null;
        for (InetAddress a : ordered) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            Socket s = new Socket();
            try {
                s.setTcpNoDelay(true);
                s.connect(new InetSocketAddress(a, port), (int) Math.min(left, Integer.MAX_VALUE));
                if (Recon.first("POOL:CONNECT", a.getHostAddress())) {
                    Recon.note("POOL:CONNECT", host + " → " + a.getHostAddress()
                            + (a instanceof Inet4Address ? "（IPv4）" : "（IPv6）"));
                }
                return s;
            } catch (IOException e) {
                last = e;
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        }
        throw last != null ? last : new IOException("no address for " + host);
    }

    /**
     * **复用前探活**：用 1 毫秒超时试着读一个字节 ——
     * - 读到 -1：对端已关 → 这条不能用；
     * - 读到数据：连接里有上一个响应残留 → 不干净，不能用；
     * - 读超时：**没有任何数据可读 = 连接还活着** → 可以复用。
     *
     * 不做这一步就会踩坑：池子里的连接被服务端悄悄关掉，
     * 复用后表现为"首片短读 / 收到半截响应"（实测踩到过）。
     */
    private static boolean isAlive(Conn c) {
        int so;
        try {
            so = c.sock.getSoTimeout();
        } catch (Throwable t) {
            return false;
        }
        try {
            c.sock.setSoTimeout(1);
            try {
                int b = c.in.read();
                return false;               // 有数据残留或已关闭（-1）都不复用
            } catch (java.net.SocketTimeoutException te) {
                return true;                // 没数据可读 = 健康
            }
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                c.sock.setSoTimeout(so);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 正常读完 body 后归还。返回值表示是否真的进了池子。 */
    public static boolean release(Conn c) {
        if (c == null) return false;
        if (c.sock == null || c.sock.isClosed() || !c.reusable) {
            c.close();
            return false;
        }
        c.idleSince = System.currentTimeMillis();
        Deque<Conn> dq = IDLE.computeIfAbsent(key(c.host, c.port, c.tls), k -> new ArrayDeque<>());
        synchronized (dq) {
            if (dq.size() >= MAX_IDLE_PER_HOST) {
                c.close();
                return false;
            }
            dq.addFirst(c);
        }
        return true;
    }

    /** 出任何问题（半读、异常、不可复用）都走这里：直接丢弃，绝不归池。 */
    public static void discard(Conn c) {
        if (c == null) return;
        c.close();
    }

    /** 丢弃所有空闲连接（界面切节点时调用：保证不再复用旧节点的连接）。 */
    public static void clearAll() {
        for (java.util.Deque<Conn> dq : IDLE.values()) {
            synchronized (dq) {
                Conn c;
                while ((c = dq.pollFirst()) != null) c.close();
            }
        }
        IDLE.clear();
    }

    /** 日志用。 */
    public static String stats() {
        int n = 0;
        for (Deque<Conn> dq : IDLE.values()) {
            synchronized (dq) {
                n += dq.size();
            }
        }
        return "idle=" + n + " hosts=" + IDLE.size();
    }

    public static void noteReuse(Conn c) {
        if (c != null && c.reused && Recon.first("POOL:REUSE", c.host)) {
            Recon.note("POOL:REUSE", "复用连接 " + c.host + "（" + stats() + "）");
        }
    }
}
