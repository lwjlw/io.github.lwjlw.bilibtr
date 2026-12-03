package io.github.lwjlw.bilibtr.proxy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.lwjlw.bilibtr.recon.Recon;

/**
 * 阶段 P0：**CDN 候选竞速 + 优选（含"锚点优先"）+ 自动测速选节点**。
 *
 * ## 一、候选与评分的两条铁律
 * - **候选地区无关**（{@link CdnCandidates}）：上游地址 ∪ 备用地址 ∪ 同家族换 host（大陆 8 + 海外 4），
 *   谁实测快用谁，不做地理偏好。签名不匹配的候选会在实测里被淘汰，所以多放候选是安全的。
 * - **评分优先看真实流量**：64KB 探测只测到握手+慢启动，排序会反
 *   （实测：探测 cosov 288 > akamai 210，持续传输却是 akamai 快 11 倍）。
 *   所以真实传输反哺 {@code EMA_REAL}；**256KB** 的自动测速（{@link AutoPicker}）写
 *   {@code PROBE_BPS}，并按下述顺序参与选路。
 *
 * ## 二、选路优先级（见 {@link #resolve}，从上到下）
 * 0. **界面手动锁定**（`pin`）；
 * 1. **自动测速已选定的节点**（{@link #autoHost}，TTL {@link #AUTO_TTL_MS}）——
 *    这是 2026-10-13 新增的：以前测速结果**只显示不生效**，"点了测速却不换节点"就是由此而来；
 * 2. **自动测速的结论**：探测最优比当前节点快 ≥{@value #PROBE_SWITCH_MARGIN}× → 换
 *    （用户定的门槛，"卡起来真的很卡"；当前节点探测失败/没测过时视为该换）；
 * 3. **锚点够用就不动**：视频自己给的节点，真实实测吞吐 ≥ `bw÷8×1.2` → 保持锚点；
 * 4. **锚点有实测但不够用**：另一节点**真实实测** ≥{@value #SWITCH_MARGIN}× 才换；
 * 5. **锚点毫无实测数据**（刚起播）→ 才用 64KB 冷启动竞速的结果。
 *
 * 防抖：**迟滞 1.2× + 最小驻留 15s + 每分钟最多切 4 次**（用户 2026-10-13 放宽，
 * 原为 20s / 2 次），另有**竞速全局节流 120s**（反复探测自身就占带宽）。
 *
 * ⚠️ 一个容易写错的地方：驻留/频率是**"做新决定"的闸门**，不能拿来否决
 * **已经做出的决定** —— 否则切换后的下一个请求（毫秒级之后）就会因为"刚切过"
 * 而退回锚点，变成每 15 秒一次的来回横跳。所以决定要记在 {@link #autoHost} 里。
 */
public final class CdnRacer {

    private static final long TTL_MS = 300_000L;
    private static final double HYSTERESIS = 1.2;
    private static final int PROBE_BYTES = 64 * 1024;
    private static final long PROBE_TIMEOUT_MS = 800L;
    /** 并行窗口：一次只跑 2 条探测，避免自己把带宽占满（参考实现同款）。 */
    private static final int WINDOW = 2;
    private static final double EMA_OLD = 0.65;
    private static final double EMA_NEW = 0.35;
    /** 目标余量：`目标 = 码率 × 1.2`（参考实现）。 */
    private static final double TARGET_MARGIN = 1.2;
    /** 无码率信息时的兜底目标（偏保守，避免在慢线路上反复横跳）。 */
    private static final double FALLBACK_TARGET_BPS = 1.5 * 1024 * 1024;
    /** 换节点门槛：另一节点必须**真实实测**快这么多倍。 */
    private static final double SWITCH_MARGIN = 1.5;
    /**
     * **自动测速**（{@link AutoPicker}）换节点的门槛：探测快 1.2× 就换。
     *
     * 比真实流量的 {@link #SWITCH_MARGIN} 松，是用户明确定的取舍
     * （原话："≥1.2x 就换，因为卡起来真的很卡"）。
     * 用 256KB 探测（不是早期会排反序的 64KB）+ 仍然保留驻留/频率限制来兜底；
     * 换完之后的真实流量评分照样会继续纠偏。
     */
    private static final double PROBE_SWITCH_MARGIN = 1.2;
    /**
     * 候选列表最多保留多少条（按 host+path 去重后）。
     *
     * 正常情况下 = 节点数 × 清晰度数，只有几十条；这个上限只是兜底，
     * 防止某些异常来源把列表撑到几百条（2026-12-01 实测攒到 645 条）。
     */
    private static final int MAX_CANDIDATES_KEPT = 64;
    /**
     * 自动测速选定的节点在这么久内一直有效。
     *
     * 为什么需要"记住一个决定"：`switchAllowed()` 的驻留/频率是**闸门**，
     * 只能用来限制"做新决定"，不能用来限制"用已有的决定"——
     * 否则切换后的下一个请求（毫秒级之后）就会因为"刚切过、不许再切"而退回锚点。
     */
    private static final long AUTO_TTL_MS = 60_000L;
    /**
     * 最小驻留：切换后至少这么久不再评估切换。
     * 参考实现的血泪结论（DESIGN §3.6）：判据互斥 + 迟滞 + 驻留，
     * 否则会 1~2 秒互切一次，**每次切换都掐断流**。
     *
     * 2026-10-13 用户要求放宽到 15 秒（"卡起来真的很卡"）：
     * 配合下面的 `MAX_SWITCH_PER_MIN = 4`，即"最快 15 秒换一次、每分钟最多 4 次"。
     */
    private static final long MIN_DWELL_MS = 15_000L;
    /** 每分钟最多切几次（用户要求"最大 15 秒换一次" ⇒ ≤4 次/分）。 */
    private static final int MAX_SWITCH_PER_MIN = 4;
    /**
     * 竞速全局节流：节点快慢是"网络→节点"的属性，不同清晰度共享同一批节点，
     * 没必要每路都重探（实测：反复探测自身就占带宽、把播放拖慢）。
     */
    private static final long MIN_RACE_INTERVAL_MS = 120_000L;

    /** 真实流量实测吞吐（B/s）—— **唯一可信的评分来源**。 */
    private static final Map<String, Double> EMA_REAL = new ConcurrentHashMap<>();
    /**
     * 探测吞吐（B/s）：早期只有 64KB 的冷启动竞速会写它，
     * 现在**自动测速（256KB，{@link AutoPicker}）也写这里**，并且会真正参与选路
     * （见 {@link #tryProbeSwitch}）—— 这就是"播放时测速然后选 CDN"的落点。
     */
    private static final Map<String, Double> PROBE_BPS = new ConcurrentHashMap<>();
    private static final Map<String, Pick> PROBE = new ConcurrentHashMap<>();
    private static final Set<String> RACING = ConcurrentHashMap.newKeySet();

    private static volatile String activeHost;

    /**
     * **自动测速选定的节点**（{@link AutoPicker} 写，{@link #resolve} 优先执行，TTL 见 {@link #AUTO_TTL_MS}）。
     *
     * 与 {@link #activeHost} 的分工：`activeHost` 只是"现在在用的是谁"（给界面显示用，
     * 选路时**只写不读**），而这个才是**决定**。
     * 没有它的话，界面/自动测速算出来的"最快节点"永远不会真的被使用 ——
     * 这正是改造前"点了测速却不换节点"的根因。
     */
    private static volatile String autoHost;
    private static volatile long autoHostAt = 0L;

    // ---------------------------------------------------------------- 界面交互状态
    /** 界面手动锁定的 host（null = 自动）。 */
    private static volatile String pinHost = null;
    /** 是否允许自动换节点（界面上的"自动切换最快"开关）。 */
    private static volatile boolean autoMode = true;
    /** 最近一次请求用到的**原始地址**与候选列表（给界面显示/测速用）。 */
    private static volatile String lastUrl = null;
    private static volatile java.util.List<String> lastCands = java.util.Collections.emptyList();
    /** 候选列表按 cid 归并：**同一个视频只增不减**，否则界面上会一会儿 2 个一会儿 13 个。 */
    private static volatile String lastCid = "";
    /**
     * **实际真正使用的那条上游地址**。
     *
     * 注意与 {@link #lastUrl} 的区别：`lastUrl` 是**播放器请求的地址**（也就是 B站 给的），
     * 而播放器会在它自己的两个备用地址之间来回换 —— 界面上如果只显示 `lastUrl`，
     * 就会出现"锁定了 hz，地址却还在 sz/hz 跳"的错觉（用户实测反馈）。
     */
    private static volatile String lastUsed = null;

    /**
     * 记录"实际走了哪条"。
     *
     * ⚠️ **只记视频流**：`lastUsed` 是全局单值，音频流的请求也会走 resolve()，
     * 而音频那条流的候选里往往没有视频锁定的节点（只能用它自己的），
     * 于是界面上的"实际走"会被音频覆盖、看起来像在乱跳（用户实测反馈：
     * "锁定了 hz，地址却 sz、hz 跳来跳去"）。
     */
    private static void noteUsed(String url, String current) {
        if (url != null && isVideoStream(current)) lastUsed = url;
    }

    public static String lastUsed() {
        return lastUsed;
    }

    /** 本次是否成功用上了手动锁定的节点（没锁则为 true）。 */
    private static volatile boolean pinApplied = true;

    public static boolean pinApplied() {
        return pinApplied;
    }
    private static volatile java.util.Map<String, String> lastHeaders = java.util.Collections.emptyMap();
    /** 全部候选的测速结果：host -> "ok|fail:bps"。 */
    private static final Map<String, String> SPEEDTEST = new ConcurrentHashMap<>();
    private static volatile long speedTestAt = 0L;

    public static void pin(String host) {
        pinHost = (host == null || host.isEmpty()) ? null : host;
        Recon.note("CDN:PIN", pinHost == null ? "恢复自动选择节点" : "手动锁定节点 " + host);
        // 立刻生效：清掉预读缓存 + 丢弃旧节点的空闲连接，
        // 这样后续请求马上走新节点，不需要重新进视频。
        Prefetcher.clearAll();
        UpstreamPool.clearAll();
        // 锁定/解锁都要丢掉"自动测速选定的节点"，让自动逻辑重新评估
        //（否则取消锁定后还会继续用上一次自动挑的节点，看起来像没解锁）
        autoHost = null;
        if (pinHost == null) {
            activeHost = null;   // 让自动逻辑重新评估
        } else {
            activeHost = pinHost;
        }
    }

    public static String pinned() {
        return pinHost;
    }

    public static void setAuto(boolean auto) {
        autoMode = auto;
        Recon.note("CDN:AUTO", auto ? "已开启自动切换最快节点" : "已关闭自动切换（用手动选择）");
        if (auto) {
            pinHost = null;
            activeHost = null;
            autoHost = null;
        }
    }

    public static boolean auto() {
        return autoMode;
    }

    /** 是不是视频流（用 URL 里的 `bw` 判断：视频远大于音频）。 */
    static boolean isVideoStream(String url) {
        return targetBps(url) >= 128 * 1024;   // 目标 ≥128KB/s（≈1Mbps）才算视频；音频只有 ~15KB/s
    }

    public static String cidOf(String url) {
        if (url == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("/upgcxcode/\\d+/\\d+/(\\d+)/").matcher(url);
        return m.find() ? m.group(1) : null;
    }

    /** 测速进度：已完成 / 总数（界面显示"测速中 3/12"）。 */
    private static final java.util.concurrent.atomic.AtomicInteger ST_DONE =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger ST_TOTAL =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 防止**两次测速并发**。
     *
     * 踩过：界面点一次、外部又触发一次 → 两个任务各跑一轮，
     * 但计数器共用一份 → 出现 `stDone=23 / stTotal=13` 这种荒唐数字。
     * 现在重复触发直接忽略。
     */
    private static final java.util.concurrent.atomic.AtomicBoolean ST_RUNNING =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 上一轮测速的开始时刻（闸门自愈用）。 */
    private static volatile long ST_STARTED_AT = 0L;
    /** 一轮测速最多算多久；超过就认为闸门漏放，强行允许下一轮。 */
    private static final long ST_MAX_MS = 25_000L;

    public static int speedTestDone() {
        // 夹一下：进度永远不该超过总数（并发/看门狗都可能多加）
        return Math.min(ST_DONE.get(), Math.max(ST_TOTAL.get(), 0));
    }

    public static int speedTestTotal() {
        return ST_TOTAL.get();
    }

    /**
     * 界面点"开始测速"时调用：对**全部候选节点**探一遍。
     *
     * 之前的实现有两个问题（用户实测反馈："点测速只显示测了一两个，其余未测速"）：
     * ① 候选只生成了 8 个，**根本就没列全**（已放宽到全表）；
     * ② 十几个探测线程**一次性全放出去**，互相抢带宽，谁也测不准，慢的半天没结果。
     *
     * 现在：按 host 去重 → **每个节点一条独立线程**（见下方"无限线程池"的说明，
     * 不再用"固定 4 个一批"——那个写法会被前 4 个里的慢节点堵死）→ 每完成一个就更新进度。
     */
    public static void speedTestAll() {
        // 已有测速在跑 → 直接忽略，避免两轮任务共用一套计数器
        if (!ST_RUNNING.compareAndSet(false, true)) {
            // ⚠️ **自愈**：闸门是靠"跑完/看门狗"放开的，万一哪条路径漏了，
            // 就会永久卡死、之后所有测速都被忽略。
            // 所以再加一条时间兜底：距上次开始超过 ST_MAX_MS 就强行放行。
            long since = System.currentTimeMillis() - ST_STARTED_AT;
            if (since < ST_MAX_MS) {
                Recon.note("CDN:TEST", "已有测速在进行（已 " + (since / 1000)
                        + "s），忽略本次重复触发");
                return;
            }
            Recon.note("CDN:TEST", "上一次测速已过去 " + (since / 1000) + "s，强行放行本次");
            ST_RUNNING.set(true);
        }
        ST_STARTED_AT = System.currentTimeMillis();
        java.util.List<String> base = new java.util.ArrayList<>(lastCands);
        java.util.Map<String, String> hdrs = lastHeaders;
        if (base.isEmpty()) {
            // 本进程没见过播放（B站 分进程）→ 用别的进程落盘的候选
            base = readCandsFile();
            hdrs = java.util.Collections.emptyMap();
            if (!base.isEmpty()) {
                Recon.note("CDN:TEST", "本进程无候选，改用落盘的 " + base.size() + " 个节点");
            }
        }
        final java.util.List<String> cands = base;
        final java.util.Map<String, String> headers = hdrs;
        if (cands.isEmpty()) {
            Recon.note("CDN:TEST", "没有候选节点可测（先播放一段视频）");
            ST_RUNNING.set(false);   // 提前返回也要放开闸门
            return;
        }

        // 按 host 去重（保留第一次出现的那条 URL —— 它带的是本视频的合法签名）
        final java.util.LinkedHashMap<String, String> byHost = new java.util.LinkedHashMap<>();
        for (String u : cands) {
            String h = Recon.hostOf(u);
            if (h != null && !byHost.containsKey(h)) byHost.put(h, u);
        }
        if (byHost.isEmpty()) {
            ST_RUNNING.set(false);   // 提前返回也要放开闸门
            return;
        }

        SPEEDTEST.clear();
        ST_TOTAL.set(byHost.size());
        ST_DONE.set(0);
        speedTestAt = System.currentTimeMillis();
        Recon.note("CDN:TEST", "开始对 " + byHost.size() + " 个节点测速（4 个一批）");

        // 直接用**无限线程池**：每个节点一条线程，谁也堵不住谁。
        //（之前用固定 4 线程：只要有一条卡住，排在后面的节点永远轮不到 → 进度停在 3/13）
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newCachedThreadPool();
        for (final java.util.Map.Entry<String, String> e : byHost.entrySet()) {
            pool.submit(() -> {
                String host = e.getKey();
                String url = e.getValue();
                long t0 = System.currentTimeMillis();
                Recon.note("CDN:TEST-START", "测 " + host);
                try {
                    // 探 256KB：64KB 太短，测出来的是握手/慢启动，排序会反
                    RangeFetcher.Result r = RangeFetcher.probe(url, headers, 256 * 1024);
                    long ms = Math.max(1, System.currentTimeMillis() - t0);
                    SPEEDTEST.put(host, r.ok ? ("1:" + (r.body.length * 1000L / ms)) : "0:0");
                    Recon.note("CDN:TEST-DONE", host + " " + (r.ok ? (r.body.length / 1024 + "KB/" + ms + "ms")
                            : "失败") + " 耗时 " + ms + "ms");
                } catch (Throwable t) {
                    SPEEDTEST.put(host, "0:0");
                    Recon.note("CDN:TEST-DONE", host + " 异常 " + t
                            + " 耗时 " + (System.currentTimeMillis() - t0) + "ms");
                } finally {
                    ST_DONE.incrementAndGet();
                    // ★ **全部探完就立刻放开闸门**，不等看门狗。
                    // 踩过：原来只有看门狗（20 秒）才放开，而测速本身只要 4 秒，
                    // 于是这 20 秒内用户再点测速**全被忽略**，界面停在上一次的状态，
                    // 看起来就是"卡在 5/13 一直排队中"。
                    if (ST_DONE.get() >= ST_TOTAL.get()) {
                        ST_RUNNING.set(false);
                    }
                }
            });
        }
        pool.shutdown();

        // ★ 看门狗：12 秒还没测完的，一律标记"超时"并收尾 —— 绝不让界面永远卡在 x/13
        // （原来 20 秒太长：探针正常只要 4 秒，用户会以为卡死。探测本身是
        //  3 秒连接 + 5 秒读、且不重试，12 秒足够覆盖最慢的活节点。）
        final java.util.Map<String, String> target = byHost;
        Thread wd = new Thread(() -> {
            try {
                Thread.sleep(12_000L);
                int stuck = 0;
                for (String h : target.keySet()) {
                    if (!SPEEDTEST.containsKey(h)) {
                        SPEEDTEST.put(h, "0:0");
                        stuck++;
                        ST_DONE.incrementAndGet();
                    }
                }
                if (stuck > 0) {
                    Recon.note("CDN:TEST", "看门狗：有 " + stuck + " 个节点 12 秒没返回，已标记超时");
                }
            } catch (InterruptedException ignored) {
            } finally {
                // 到这里这一轮肯定结束了 → 放开闸门，允许下一次测速
                ST_RUNNING.set(false);
            }
        }, "btr-test-wd");
        wd.setDaemon(true);
        wd.start();
    }

    private static final String CANDS_FILE = "btr-cands.txt";

    /** 把候选列表写到 B站 目录（**跨进程共享**：ConfigServer 未必和播放在同一进程）。 */
    private static void writeCandsFile(java.util.List<String> cands) {
        try {
            java.io.File dir = io.github.lwjlw.bilibtr.recon.AppHolder.reconDir();
            if (dir == null) return;
            StringBuilder sb = new StringBuilder();
            for (String u : cands) sb.append(u).append('\n');
            java.io.File f = new java.io.File(dir, CANDS_FILE);
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f, false);
            try {
                fos.write(sb.toString().getBytes("UTF-8"));
                fos.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 从文件读候选（本进程没有时用）。 */
    private static java.util.List<String> readCandsFile() {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            java.io.File dir = io.github.lwjlw.bilibtr.recon.AppHolder.reconDir();
            if (dir == null) return out;
            java.io.File f = new java.io.File(dir, CANDS_FILE);
            if (!f.isFile()) return out;
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) out.add(line);
                }
            } finally {
                r.close();
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static long speedTestAt() {
        return speedTestAt;
    }

    public static String speedTestResult(String host) {
        return SPEEDTEST.get(host);
    }

    public static java.util.List<String> candidates() {
        return lastCands;
    }

    public static String lastUrl() {
        return lastUrl;
    }
    private static volatile long lastSwitchAt = 0L;
    private static volatile long lastRaceAt = 0L;
    private static final java.util.ArrayDeque<Long> SWITCH_TIMES = new java.util.ArrayDeque<>();

    private CdnRacer() {
    }

    private static final class Pick {
        final String host;
        final long at = System.currentTimeMillis();

        Pick(String host) {
            this.host = host;
        }

        boolean expired() {
            return System.currentTimeMillis() - at > TTL_MS;
        }
    }

    // ------------------------------------------------------------------ 决策

    /**
     * 解析本次请求该用哪条上游地址。
     *
     * @return 选中的**完整地址**（签名来自候选本身，不会拼错）；没结论时返回 `current`
     */
    public static String resolve(String id, String current, Map<String, String> headers) {
        try {
            List<String> cands = CdnCandidates.expand(current, AltRegistry.get(id));
            // ⚠️ 只记**视频流**：音频流（bw≈100kbps）只有 2 个候选，
            //    会把界面上的节点列表冲成 2 行、切来切去（实测现象）。
            if (isVideoStream(current)) {
                lastUrl = current;
                lastHeaders = headers;
                String cid = cidOf(current);
                if (cid == null) cid = "";
                if (!cid.equals(lastCid) || lastCands.isEmpty()) {
                    // 换了视频：重新开始累积
                    //
                    // ⚠️ **必须同时清空"本片实际用量"**（用户实测反馈：
                    // "换一个视频之后，本片实际用量的部分还会继承上一个视频的统计数据"）。
                    // HOST_BYTES 原来是进程级累加、从不重置，所以面板上永远显示的是
                    // 从进程启动到现在的总账，而不是"本片"。
                    // 首次进入（lastCid 为空）不用清，清了也无害。
                    if (!cid.isEmpty() && !cid.equals(lastCid)) {
                        resetHostStats();
                    }
                    lastCid = cid;
                    lastCands = new java.util.ArrayList<>(cands);
                } else {
                    // 同一个视频：**并集**（不同清晰度/不同来源给的候选不一样）
                    //
                    // ⚠️ 去重键必须是 **host + path**，不能用整条 URL：
                    //    B站 每次 playurl 都会换签名（`V=...&deadline=...&upsig=...`），
                    //    按整条 URL 去重永远命中不了 → 一次播放能攒到 645 条、同一 host 约 50 条
                    //    （2026-12-01 实测 `btr-cands.txt` 448KB）→ 选路/探测/写文件都变慢。
                    //    同 host+path 视为同一份内容 → **用新签名原位覆盖**（保持列表顺序稳定）。
                    java.util.List<String> merged = new java.util.ArrayList<>(lastCands);
                    for (String u : cands) {
                        int idx = indexOfHostPath(merged, u);
                        if (idx >= 0) merged.set(idx, u);
                        else merged.add(u);
                    }
                    // 兜底：正常情况下 host×清晰度 只有几十条；超过 64 条说明有异常来源，
                    // 截断避免无界增长（截掉的是尾部、最不常用的）。
                    if (merged.size() > MAX_CANDIDATES_KEPT) {
                        merged = new java.util.ArrayList<>(
                                merged.subList(0, MAX_CANDIDATES_KEPT));
                    }
                    lastCands = merged;
                }
                writeCandsFile(lastCands);
                // ★ 用户点名要的能力：**进视频后自动对这条视频的全部候选测速，然后选最快的那条**
                //   （不需要打开 btr 软件）。延时 + 限窗都在 AutoPicker 里，避免抢起播的带宽。
                AutoPicker.onNewVideo(cid, lastCands, headers);
            }
            if (cands.size() < 2) return current;
            String key = keyOf(cands);
            String anchor = Recon.hostOf(current);
            if (anchor == null) return current;

            // ⓪ **界面手动锁定**优先级最高
            String pin = pinHost;
            if (pin != null) {
                String u = urlWithHost(cands, pin);
                if (u != null) {
                    noteUsed(u, current);
                    pinApplied = true;
                    return u;
                }
                // 锁定的节点**不在这条流的候选里**（B站 没给、也换不出来，比如签名体系不同）
                pinApplied = false;
                if (Recon.first("CDN:PIN-MISS", pin)) {
                    Recon.note("CDN:PIN-MISS", "锁定的 " + pin
                            + " 不在这条流的候选里 → 本次只能用它自己的地址");
                }
            } else {
                pinApplied = true;
            }
            // 关了自动切换又没锁定 → 就用视频自己给的地址
            if (!autoMode) {
                noteUsed(current, current);
                return current;
            }

            // ⓪.5 **自动测速已选定的节点** → 在 TTL 内直接执行这个决定
            //     （驻留/频率是"做新决定"的闸门，不能拿来否决已经做出的决定）
            String auto = autoHost;
            if (auto != null) {
                if (System.currentTimeMillis() - autoHostAt < AUTO_TTL_MS) {
                    String au = urlWithHost(cands, auto);
                    if (au != null) {
                        noteUsed(au, current);
                        return au;
                    }
                }
                autoHost = null;   // 不在候选里 / 已过期 → 回到常规评估
            }

            // ⓪.6 **自动测速的结论**：探测明确更快（≥1.2×）→ 换过去（用户要求：测速选最快）
            String probePick = tryProbeSwitch(current, cands, "自动测速");
            if (probePick != null) {
                noteUsed(probePick, current);
                return probePick;
            }

            double target = targetBps(current);
            Double anchorEma = EMA_REAL.get(anchor);

            // ① 锚点够用 → 不动（锚点优先）
            if (anchorEma != null && anchorEma >= target) {
                activeHost = anchor;
                noteUsed(current, current);
                if (Recon.first("CDN:KEEP", anchor)) {
                    Recon.note("CDN:KEEP", "锚点 " + shortHost(anchor) + " 实测 " + kb(anchorEma)
                            + " ≥ 目标 " + kb(target) + " → 保持不动（锚点优先）");
                }
                return current;
            }

            // ② 锚点有实测但不够用 → 只在"另有真实实测明显更快"时换
            if (anchorEma != null) {
                HostBps best = bestRealExcept(cands, anchor);
                if (best != null && best.bps >= anchorEma * SWITCH_MARGIN) {
                    if (switchAllowed()) {
                        markSwitch();
                        activeHost = best.host;
                        // ★ 必须记住这个决定：否则下一个请求（毫秒级之后）会因为
                        //   "刚切过、驻留期内不许再切" 而退回锚点 —— 变成 15 秒一次的来回横跳。
                        autoHost = best.host;
                        autoHostAt = System.currentTimeMillis();
                        noteUsed(urlWithHost(cands, best.host), current);
                        Recon.note("CDN:SWITCH", "锚点 " + shortHost(anchor) + "=" + kb(anchorEma)
                                + " 不够（目标 " + kb(target) + "）→ 换 " + shortHost(best.host)
                                + "=" + kb(best.bps) + "（真实实测 ≥" + SWITCH_MARGIN + "×）");
                        // 自动换节点都提示用户（同样受 `toast=` 开关与 5 秒限流约束）
                        ToastNotifier.show("BiliBTR：实测更快，已换到 " + shortHost(best.host)
                                + "（原 " + shortHost(anchor) + "，" + kb(best.bps) + "）");
                        return urlWithHost(cands, best.host);
                    }
                    if (Recon.first("CDN:HOLD", best.host)) {
                        Recon.note("CDN:HOLD", "本可换到 " + shortHost(best.host)
                                + "，但受驻留/频率限制，暂缓");
                    }
                    return current;
                }
                if (Recon.first("CDN:KEEP-UNDER", anchor)) {
                    Recon.note("CDN:KEEP", "锚点 " + shortHost(anchor) + "=" + kb(anchorEma)
                            + " 低于目标 " + kb(target) + "，但**没有可信的更优节点** → 不猜、保持");
                }
                return current;
            }

            // ③ 锚点毫无实测数据 → 冷启动：才用探测结果
            Pick p = PROBE.get(key);
            if (p != null && !p.expired()) {
                String u = urlWithHost(cands, p.host);
                if (u != null) {
                    if (!p.host.equals(anchor) && Recon.first("CDN:COLD", p.host)) {
                        Recon.note("CDN:COLD", "起播冷启动：探测优选 " + shortHost(p.host)
                                + "（锚点 " + shortHost(anchor) + " 尚无实测）");
                    }
                    activeHost = p.host;
                    noteUsed(u, current);
                    return u;
                }
            }
            startRace(key, cands, headers);
            noteUsed(current, current);
            return current;
        } catch (Throwable t) {
            return current;
        }
    }

    /** 每节点累计字节/请求数（测速面板用）。 */
    private static final Map<String, long[]> HOST_BYTES = new ConcurrentHashMap<>();

    /** 给测速面板用的一行。 */
    public static final class HostStat {
        public String host;
        public long bytes;
        public long reqs;
    }

    /** 按传输量从大到小返回各节点统计。 */
    public static java.util.List<HostStat> hostStats() {
        java.util.List<HostStat> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : HOST_BYTES.entrySet()) {
            HostStat h = new HostStat();
            h.host = e.getKey();
            h.bytes = e.getValue()[0];
            h.reqs = e.getValue()[1];
            out.add(h);
        }
        Collections.sort(out, (a, b) -> Long.compare(b.bytes, a.bytes));
        return out;
    }

    /**
     * 清空「本片实际用量」。
     *
     * 换视频（cid 变了）时调用 —— 否则面板上显示的是**从进程启动到现在的总账**，
     * 换了片还在继承上一部的数据（用户实测反馈）。
     *
     * 注意：**只清用量，不清评分**（{@code EMA_REAL}）。
     * 评分衡量的是"这个节点本身快不快"，跨视频保留才有意义；
     * 而用量是"这一片从这个节点下了多少"，必须按片重置。
     */
    private static void resetHostStats() {
        int n = HOST_BYTES.size();
        HOST_BYTES.clear();
        // ★ 探测分也要清：它是**带着上一部视频的签名**测出来的。
        //   不清的话，新视频起播的一瞬间就会拿"上一部的最快节点"直接换过去，
        //   而那个节点对新视频的地址不一定收（换 host 出来的候选可能 403）。
        //   正确顺序是：先用视频自己给的锚点起播 → 5 秒后自动测速 → 再决定换不换。
        //   （真实流量评分 EMA_REAL **不清**：它是"这个节点本身快不快"，跨视频才有意义。）
        PROBE_BPS.clear();
        if (n > 0) {
            Recon.note("CDN:STATS", "换视频 → 已清空上一片的节点用量统计（" + n + " 个节点）");
        }
    }

    /** 真实流量反哺：每完成一次上游传输就记一笔。**评分只认这个。** */
    public static void record(String host, long bytes, long ms) {
        if (host == null || bytes <= 0 || ms <= 0) return;
        try {
            double bps = bytes * 1000.0 / ms;
            EMA_REAL.merge(host, bps, (old, nw) -> old * EMA_OLD + nw * EMA_NEW);
            long[] acc = HOST_BYTES.computeIfAbsent(host, k -> new long[2]);
            synchronized (acc) {
                acc[0] += bytes;
                acc[1]++;
            }
            if (activeHost == null) activeHost = host;
        } catch (Throwable ignored) {
        }
    }

    public static String activeHost() {
        return activeHost;
    }

    /** 日志用：真实实测评分摘要。 */
    public static String emaSummary() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Double> e : EMA_REAL.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(shortHost(e.getKey())).append('=').append(kb(e.getValue()));
        }
        return sb.length() == 0 ? "(无真实数据)" : sb.toString();
    }

    // ------------------------------------------------------------------ 目标码率

    /** 目标速率 = URL 里的 `bw`(bit/s) ÷ 8 × 1.2；没有就用兜底值。 */
    static double targetBps(String url) {
        try {
            long bw = queryLong(url, "bw");
            if (bw > 0) return bw / 8.0 * TARGET_MARGIN;
        } catch (Throwable ignored) {
        }
        return FALLBACK_TARGET_BPS;
    }

    private static long queryLong(String url, String name) {
        int q = url.indexOf('?');
        if (q < 0) return -1;
        for (String kv : url.substring(q + 1).split("&")) {
            int e = kv.indexOf('=');
            if (e <= 0) continue;
            if (name.equals(kv.substring(0, e))) {
                try {
                    return Long.parseLong(kv.substring(e + 1).trim());
                } catch (Throwable t) {
                    return -1;
                }
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ 选路辅助

    private static final class HostBps {
        String host;
        double bps;
    }

    // ------------------------------------------------------------------ 自动测速 → 选路

    /**
     * 接收一轮自动测速的结果（由 {@link AutoPicker} 调用）。
     *
     * @param bpsByHost host → 实测吞吐（B/s）；**0 表示探测失败**（也要记，界面要显示"不可用"）
     *
     * 同时写两份：`PROBE_BPS`（选路用）和 `SPEEDTEST`（界面列表用）——
     * 这样用户打开界面时，看到的就是"模块自己测出来的"结果，不用再手点一次。
     */
    public static void applyProbeScores(Map<String, Double> bpsByHost) {
        if (bpsByHost == null) return;
        for (Map.Entry<String, Double> e : bpsByHost.entrySet()) {
            String h = e.getKey();
            double v = e.getValue() == null ? 0 : e.getValue();
            if (v > 0) {
                PROBE_BPS.put(h, v);
                SPEEDTEST.put(h, "1:" + (long) v);
            } else {
                // 探测失败：**不清掉旧分**（可能只是这一轮抖了），但界面要显示为不可用
                SPEEDTEST.put(h, "0:0");
            }
        }
        speedTestAt = System.currentTimeMillis();
    }

    /**
     * 候选里探测最快的那条（用 {@link #PROBE_BPS}）。
     * 只返回"有有效探测分"的节点；全都没分则返回 null。
     */
    private static HostBps bestProbe(List<String> cands) {
        HostBps best = null;
        for (String u : cands) {
            String h = Recon.hostOf(u);
            if (h == null) continue;
            Double v = PROBE_BPS.get(h);
            if (v == null || v <= 0) continue;
            if (best == null || v > best.bps) {
                best = new HostBps();
                best.host = h;
                best.bps = v;
            }
        }
        return best;
    }

    /**
     * 用**自动测速**的分数决定要不要换节点（用户要求：探测快 ≥1.2× 就换）。
     *
     * 判据（全部满足才换）：
     * 1. 有候选、没被手动锁定、没关自动；
     * 2. 探测最优 ≠ 当前节点；
     * 3. 探测最优 ≥ 当前节点探测分 × {@link #PROBE_SWITCH_MARGIN}
     *    （当前节点没测出分 / 探测失败时，视为"该换"——一个测不通的节点没有理由留着）；
     * 4. 过 {@link #switchAllowed}（15 秒驻留 + 每分钟 ≤4 次）。
     *
     * @return 换过去的完整地址；null = 不需要换 / 不允许换
     * @param current 本次请求的上游地址（**必须按它来换 host**，见下面的警告）
     * @param cands   本次请求自己的候选（按 host 有探测分）
     * @param reason 这次决策的来源（"进视频" / "stall" / …），只用于日志与 Toast 文案
     */
    private static String tryProbeSwitch(String current, List<String> cands, String reason) {
        try {
            if (cands == null || cands.size() < 2) return null;
            if (pinHost != null || !autoMode) return null;
            HostBps best = bestProbe(cands);
            if (best == null) return null;
            String anchor = Recon.hostOf(current);
            String curHost = activeHost != null ? activeHost : anchor;
            if (curHost != null && curHost.equals(best.host)) {
                // 探测确认"现在这条路就是最快的" → 给这个决定续期。
                // 不续期的话，TTL 一到就会掉回"锚点优先"分支、又切回锚点，变成 60 秒一次的横跳。
                // （当前用的就是锚点时不续期：那会把"真实流量换节点"的判断也一起冻住。）
                if (!best.host.equals(anchor)) {
                    autoHost = best.host;
                    autoHostAt = System.currentTimeMillis();
                }
                return null;
            }

            Double curBps = curHost == null ? null : PROBE_BPS.get(curHost);
            boolean curBad = curBps == null || curBps <= 0;
            if (!curBad && best.bps < curBps * PROBE_SWITCH_MARGIN) {
                if (Recon.first("CDN:AUTO-KEEP", curHost + "|" + best.host)) {
                    Recon.note("CDN:AUTO-KEEP", "自动测速最优 " + shortHost(best.host) + "="
                            + kb(best.bps) + " 未达当前 " + shortHost(curHost) + "=" + kb(curBps)
                            + " 的 " + PROBE_SWITCH_MARGIN + "× → 不换");
                }
                return null;
            }
            if (!switchAllowed()) {
                if (Recon.first("CDN:AUTO-HOLD", best.host)) {
                    Recon.note("CDN:AUTO-HOLD", "本可切到 " + shortHost(best.host)
                            + "，但受 15 秒驻留/每分钟 4 次限制，暂缓");
                }
                return null;
            }
            // ⚠️ **必须用 current 换 host**（2026-12-03 修）：
            //    `lastCands` 是**视频级**候选池（音频/不同清晰度混在一起，见 resolve 里的
            //    `isVideoStream` 分支）。早先这里用 `urlWithHost(lastCands, best.host)`，
            //    按 host 从池里捞出的可能是**别的流**的整条 URL —— 音频请求被换成视频地址，
            //    播放器拿视频字节当音频解码 → **声音直接消失**。
            //    现在只换 host、path/query 一律保持当前请求的。
            String u = CdnCandidates.swapHost(current, best.host);
            if (u == null) return null;

            markSwitch();
            autoHost = best.host;
            autoHostAt = System.currentTimeMillis();
            activeHost = best.host;
            // 立刻生效：丢弃旧节点的空闲连接。
            // ⚠️ **不清预读缓存**：缓存键是文件路径，换节点拿到的还是同一个文件的字节，
            //    清掉只会白白浪费已经预读好的数据（`pin()` 清是因为那是用户手动操作，
            //    语义上要求"完全重新开始"）。
            UpstreamPool.clearAll();
            Recon.note("CDN:AUTO-SWITCH", "自动测速选了 " + shortHost(best.host) + "=" + kb(best.bps)
                    + (curBad ? "（当前 " + shortHost(curHost) + " 探测失败/未测）"
                              : " ≥ 当前 " + shortHost(curHost) + "=" + kb(curBps)
                                + " ×" + PROBE_SWITCH_MARGIN)
                    + " → 已切换");
            // ★ Toast 必须在这里发（2026-10-13 修）：这才是"真正做切换决策"的唯一地方。
            //   之前只在 AutoPicker 的"卡顿触发"分支里发，于是 resolve() 里按探测分换节点时
            //   **一次提示都没有**（用户实测反馈"切换节点的 toast 始终没显示"）。
            ToastNotifier.show("BiliBTR：" + ("stall".equals(reason) ? "检测到卡顿，" : "")
                    + "已测速换到 " + shortHost(best.host)
                    + "（原 " + shortHost(curHost) + "，实测 " + kb(best.bps) + "）");
            return u;
        } catch (Throwable t) {
            Recon.note("CDN:AUTO-ERR", String.valueOf(t));
            return null;
        }
    }

    /**
     * {@link AutoPicker} 测完一轮后**立刻**执行一次选路（不用等播放器下一个请求）。
     *
     * @return 换过去的地址；null = 没换
     */
    public static String selectByProbe(String reason) {
        String base = lastUrl;
        String anchor = base == null ? null : Recon.hostOf(base);
        boolean switched = tryProbeSwitch(base, lastCands, reason) != null;
        if (!switched && Recon.first("AUTO:NO-SWITCH", reason)) {
            Recon.note("AUTO:NO-SWITCH", "本轮自动测速（" + reason
                    + "）没有换节点：当前 " + shortHost(activeHost) + " 已是最优或未达门槛");
        }
        // 同样只换 host、保持这条流的 path/query（不要再从候选池里捞）
        return switched && base != null ? CdnCandidates.swapHost(base, autoHost) : null;
    }

    /** 候选里"除 anchor 外卖真实实测最好的"。**只认真实流量，不认探测。** */
    private static HostBps bestRealExcept(List<String> cands, String anchor) {
        HostBps best = null;
        for (String u : cands) {
            String h = Recon.hostOf(u);
            if (h == null || h.equals(anchor)) continue;
            Double v = EMA_REAL.get(h);
            if (v == null) continue;
            if (best == null || v > best.bps) {
                best = new HostBps();
                best.host = h;
                best.bps = v;
            }
        }
        return best;
    }

    private static void startRace(String key, List<String> cands, Map<String, String> headers) {
        if (System.currentTimeMillis() - lastRaceAt <= MIN_RACE_INTERVAL_MS) return;   // 全局节流
        if (!RACING.add(key)) return;
        final List<String> list = new ArrayList<>(cands);
        final String anchor = Recon.hostOf(cands.get(0));
        Thread t = new Thread(() -> {
            try {
                // ⚠️ 起播那一刻带宽最紧张，探测自己会抢带宽、把起播拖慢（实测：起播 284ms → 1273ms）。
                // 所以**延后 3 秒**再做；而且如果那时锚点已经有真实实测数据，就干脆不探了。
                Thread.sleep(3000L);
                if (anchor != null && EMA_REAL.get(anchor) != null) {
                    Recon.note("CDN:RACE-SKIP", "锚点 " + shortHost(anchor)
                            + " 已有实测数据，无需探测（省带宽）");
                    return;
                }
                lastRaceAt = System.currentTimeMillis();
                probeRace(key, list, headers);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                RACING.remove(key);
            }
        }, "btr-cdn-racer");
        t.setDaemon(true);
        t.start();
    }

    private static boolean switchAllowed() {
        long now = System.currentTimeMillis();
        if (now - lastSwitchAt < MIN_DWELL_MS) return false;
        synchronized (SWITCH_TIMES) {
            while (!SWITCH_TIMES.isEmpty() && now - SWITCH_TIMES.peekFirst() > 60_000L) {
                SWITCH_TIMES.pollFirst();
            }
            return SWITCH_TIMES.size() < MAX_SWITCH_PER_MIN;
        }
    }

    private static void markSwitch() {
        long now = System.currentTimeMillis();
        lastSwitchAt = now;
        synchronized (SWITCH_TIMES) {
            SWITCH_TIMES.addLast(now);
        }
    }

    // ------------------------------------------------------------------ 冷启动探测

    private static void probeRace(String key, List<String> cands, Map<String, String> headers) {
        List<Probe> probes = new ArrayList<>();
        for (int i = 0; i < cands.size(); i += WINDOW) {
            List<Thread> batch = new ArrayList<>();
            List<Probe> out = Collections.synchronizedList(new ArrayList<>());
            for (int k = i; k < Math.min(i + WINDOW, cands.size()); k++) {
                final String url = cands.get(k);
                Thread t = new Thread(() -> {
                    long s = System.currentTimeMillis();
                    RangeFetcher.Result r = RangeFetcher.fetch(url, "GET", headers, 0, PROBE_BYTES - 1, 1);
                    long ms = Math.max(1, System.currentTimeMillis() - s);
                    Probe pr = new Probe();
                    pr.host = Recon.hostOf(url);
                    pr.ok = r.ok;
                    pr.bps = r.ok ? (r.body.length * 1000L / ms) : 0;
                    if (pr.ok) PROBE_BPS.put(pr.host, (double) pr.bps);
                    out.add(pr);
                }, "btr-race-probe");
                t.setDaemon(true);
                batch.add(t);
                t.start();
            }
            for (Thread t : batch) {
                try {
                    t.join(PROBE_TIMEOUT_MS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            probes.addAll(out);
        }

        Probe best = null;
        int okCount = 0;
        StringBuilder sb = new StringBuilder();
        for (Probe p : probes) {
            if (p.ok) okCount++;
            if (sb.length() > 0) sb.append(", ");
            sb.append(shortHost(p.host)).append('=').append(p.ok ? kb(p.bps) : "FAIL");
            if (p.ok && (best == null || p.bps > best.bps)) best = p;
        }
        if (best == null) {
            Recon.note("CDN:RACE", "候选{" + sb + "} 全部失败 → 保持原地址");
            return;
        }
        Pick old = PROBE.get(key);
        String chosen = best.host;
        if (old != null && !old.expired() && !old.host.equals(best.host)) {
            chosen = old.host;   // 探测噪声大，没明显优势就不换
        }
        PROBE.put(key, new Pick(chosen));
        Recon.note("CDN:RACE", "候选 " + probes.size() + " 个（可用 " + okCount + "）：{" + sb
                + "} → 冷启动优选 " + shortHost(chosen) + "（仅当锚点无实测时才用）");
    }

    private static final class Probe {
        String host;
        boolean ok;
        long bps;
    }

    // ------------------------------------------------------------------ 小工具

    /**
     * 找"同 host + 同 path"的条目下标（签名不同但指向同一份内容）；没有返回 -1。
     *
     * 为什么不比较整条 URL：B站 每次 playurl 都会换签名，整条比较永远去不掉重。
     */
    private static int indexOfHostPath(List<String> list, String url) {
        String h = Recon.hostOf(url);
        String p = pathOfUrl(url);
        if (h == null || p == null) return -1;
        for (int i = 0; i < list.size(); i++) {
            String v = list.get(i);
            if (h.equals(Recon.hostOf(v)) && p.equals(pathOfUrl(v))) return i;
        }
        return -1;
    }

    /** 只取 URL 的 path 部分（不解析 query，不做正则；非法 URL 返回 null）。 */
    private static String pathOfUrl(String u) {
        if (u == null) return null;
        int s = u.indexOf("://");
        if (s < 0) return null;
        int p = u.indexOf('/', s + 3);
        if (p < 0) return null;
        int q = u.indexOf('?', p);
        return q < 0 ? u.substring(p) : u.substring(p, q);
    }

    private static String keyOf(List<String> urls) {
        List<String> hosts = new ArrayList<>();
        for (String u : urls) {
            String h = Recon.hostOf(u);
            if (h != null && !hosts.contains(h)) hosts.add(h);
        }
        Collections.sort(hosts);
        return String.join("|", hosts).toLowerCase(Locale.US);
    }

    private static String urlWithHost(List<String> cands, String host) {
        if (host == null) return null;
        for (String u : cands) {
            if (host.equals(Recon.hostOf(u))) return u;
        }
        return null;
    }

    private static String shortHost(String h) {
        if (h == null) return "-";
        int dot = h.indexOf('.');
        return dot > 0 ? h.substring(0, dot) : h;
    }

    private static String kb(double bps) {
        if (bps >= 1048576) return String.format(Locale.US, "%.2fMB/s", bps / 1048576.0);
        return String.format(Locale.US, "%.0fKB/s", bps / 1024.0);
    }
}
