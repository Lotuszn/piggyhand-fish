package com.piggyhand.fish.task;

import android.app.Application;
import android.content.Context;

import com.piggyhand.fish.config.ConfigManager;
import com.piggyhand.fish.core.RhFileLog;
import com.piggyhand.fish.core.RhLocationContext;
import com.piggyhand.fish.core.RhRuntime;
import com.piggyhand.fish.net.RhReport;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Random;

import de.robv.android.xposed.XposedBridge;

/**
 * 现金签到（天天红包「更多红包」任务面板）——2026-11-26。
 *
 * 两条线，接口全部来自 H5 包 pages/home/index.js：
 *  ① 自动领红包：scene.query 拉清单 → 按 status 推进
 *       INIT     → scene.receive(taskParams 全量)
 *       ACCEPTED → scene.trigger({deliveryId, implId, sceneId})
 *       AWARDING → scene.award({sceneId, deliveryId, implId, awardIndex})
 *     奖励是「红包个数」（rewards[].result.finalCount / ownCount，unit=个），不是金额。
 *  ② 自动开红包：signin.cash.main 取 redEnvNum → 循环 signin.cash.open 直到归零。
 *     main/open 都要求 data.asac（会话内从闲鱼自产请求里捕获，见 RhLocationContext），
 *     缺了恒报 FAIL_SYS_BIZPARAM_MISSED::缺少业务参数asac。包内不放任何固定 asac 字面量。
 *
 * LVL 门（LvlLedger，rh_task_lvl.json）：每个 deliveryId 当日最多推进 2 次，
 * 跨天 ensure 自动清零；失败也计数，避免反复打同一任务把账号钉进风控窗口。
 *
 * 触发实例：TaskRegistry 的 CASHSIGN / CASHOPEN 命令，或引擎就绪自启（开关见 ConfigManager）。
 */
public final class RhCashSignTask {

    /* ---------------- 接口名（外置：活动改名只动这里） ---------------- */
    static final String API_QUERY = "mtop.taobao.pentaprism.scene.query";
    static final String API_RECEIVE = "mtop.taobao.pentaprism.scene.receive";
    static final String API_TRIGGER = "mtop.taobao.pentaprism.scene.trigger";
    static final String API_AWARD = "mtop.taobao.pentaprism.scene.award";
    static final String API_MAIN = "mtop.idle.play.signin.cash.main";
    static final String API_OPEN = "mtop.idle.play.signin.cash.open";
    /** 广告任务：ad.query 取一次性 token → event.query 预检 → event.push 上报，全程协议，不起页面 */
    static final String API_AD_QUERY = "mtop.taobao.idle.play.ad.query";
    static final String API_AD_PUSH = "mtop.taobao.idle.play.ad.event.push";
    static final String API_AD_EVENT_QUERY = "mtop.taobao.idle.play.ad.event.query";

    /** 开红包单轮上限：redEnvNum 异常大时防死循环（正常十几到几十） */
    private static final int OPEN_MAX = 120;
    /** 单接口等待上限 */
    private static final long T_QUERY = 9000L;
    private static final long T_ACTION = 9000L;
    /**
     * 电商任务 push 后的翻转等待：scene.query 的状态从 ACCEPTED 变 AWARDING 不是同步的。
     * 现场观察 2~8s，给到 15s；超时按「已上报、下轮再收」处理，不算失败。
     */
    private static final long AD_TURN_WAIT = 15000L;
    /** 电商任务 push 重试：服务端 token 有「先失败后成功」的时序窗口，30s 后才认账（日志实证） */
    private static final int AD_PUSH_TRIES = 4;
    private static final long AD_PUSH_GAP = 30000L;
    /** 商城停留秒数上下限：rewardDuration 由回包给（15/20），夹在区间内防脏值 */
    private static final int AD_BROWSE_MIN = 12;
    private static final int AD_BROWSE_MAX = 32;
    /**
     * 单任务单轮最多推几轮。循环任务（desc 里写「3次」、progress.maxTimes=3）必须当日做满，
     * 否则永远差一次；上限 3 与当前服务端下发的 maxTimes 一致，超过也没有第 4 次可做。
     */
    private static final int ROUNDS_MAX = 3;

    private static final Random RND = new Random();
    /** 进程内防重入：UI 连点 / 自启与手动撞车 */
    private static volatile boolean claiming = false;
    private static volatile boolean opening = false;
    /**
     * 已消费过的商城 token。token 是一次性的：连做两个商城任务时 ad.query 响应文件可能还停在
     * 上一笔（时间戳差在 1.5s 容差内），不挡住就会把旧 token 再推一次，服务端回
     * FAIL_BIZ_SERVER_ERROR / 重复上报。只保最近若干条，防长跑内存增长。
     */
    private static final java.util.LinkedHashSet<String> USED_TOKENS =
            new java.util.LinkedHashSet<String>();
    private static final int USED_TOKENS_MAX = 64;

    private RhCashSignTask() {
    }

    private static void log(String msg) {
        XposedBridge.log("[RewardHook] " + msg);
        RhFileLog.write(msg);
    }

    /* ---------------- 进度读数（progress 对象是服务端权威口径） ----------------
     * scene.query 的每条 task 带 progress：
     *   times     已做次数（0..maxTimes）
     *   maxTimes  当日上限（单次任务恒 1，循环任务 3）
     *   needTimes 还差几次
     *   reachLimit 是否封顶（true 时再推只会 REACH_UPPER_LIMIT）
     *   status    progress 侧状态，与外层 task.status 同值
     * 全部是字符串下发（"3"/"0"/"true"），optInt/optBoolean 读不到，必须走 optString 自己转。
     */
    private static int progInt(JSONObject task, String key, int def) {
        try {
            JSONObject p = task == null ? null : task.optJSONObject("progress");
            if (p == null) return def;
            String v = p.optString(key, "").trim();
            if (v.length() == 0 || "-1".equals(v)) return def;
            return Integer.parseInt(v);
        } catch (Throwable t) {
            return def;
        }
    }

    private static boolean progBool(JSONObject task, String key) {
        try {
            JSONObject p = task == null ? null : task.optJSONObject("progress");
            return p != null && "true".equalsIgnoreCase(p.optString(key, "").trim());
        } catch (Throwable t) {
            return false;
        }
    }

    /** "2/3"，单次任务返回空串（不往报告里塞噪音） */
    private static String progText(JSONObject task) {
        int m = progInt(task, "maxTimes", 1);
        if (m <= 1) return "";
        return progInt(task, "times", 0) + "/" + m;
    }

    /** 报告用的短名：去掉「（3次）」这类后缀，避免一行放不下 */
    private static String shortTitle(JSONObject task) {
        String t = optTitle(task);
        int i = t.indexOf('（');
        if (i > 0) t = t.substring(0, i);
        return t.length() > 8 ? t.substring(0, 8) : t;
    }

    /* ---------------- 引擎就绪自启 ---------------- */

    /** 引擎就绪调用：主进程 + 开关打开 + 当日未跑过才启动（异步，不阻塞自启线） */
    public static void autoRunDaily(final Context ctx) {
        try {
            String proc = null;
            try {
                proc = (String) Application.class.getMethod("getProcessName").invoke(null);
            } catch (Throwable ignored) {
            }
            if (proc != null && proc.contains(":")) return; // 只在主进程跑

            ConfigManager cfg = ConfigManager.load();
            final boolean doClaim = cfg == null || cfg.cashSignClaim;
            final boolean doOpen = cfg == null || cfg.cashSignOpen;
            if (!doClaim && !doOpen) {
                log("[cashsign] auto-run disabled by config");
                return;
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(8000L); // 让自启线上其它引擎先起，避免同时抢响应通道
                        if (doClaim) runClaim(ctx);
                        if (doOpen) runOpen(ctx);
                    } catch (Throwable t) {
                        log("[cashsign] autorun fail: " + t);
                    }
                }
            }, "rh-cashsign-auto").start();
        } catch (Throwable t) {
            log("[cashsign] autoRunDaily err: " + t);
        }
    }

    /* ---------------- ① 自动领红包 ---------------- */

    /**
     * 全量推进任务面板：query → (receive|trigger|award)*，逐任务受 LVL 门限次。
     * @return 报告全文（同时落盘 rh_tasks_cashsign.txt）
     */
    public static String runClaim(Context ctx) {
        if (claiming) return "SKIP busy";
        claiming = true;
        long t0 = System.currentTimeMillis();
        RhReport rep = new RhReport();
        try {
            String scene = sceneOf();
            rep.append("现金签到·自动领红包  scene=").append(scene).append('\n');

            JSONObject q = call(ctx, API_QUERY, "{\"sceneId\":\"" + scene + "\"}", T_QUERY);
            if (q == null) {
                rep.append("查询任务清单超时（响应未落盘）\n");
                return finish(ctx, rep, t0, "rh_tasks_cashsign.txt", "[cashsign] claim");
            }
            JSONObject qd = q.optJSONObject("data");
            if (qd == null || !"success".equals(qd.optString("errorCode"))) {
                rep.append("查询失败: ").append(briefRet(q)).append('\n');
                return finish(ctx, rep, t0, "rh_tasks_cashsign.txt", "[cashsign] claim");
            }
            JSONArray list = qd.optJSONArray("model");
            int n = list == null ? 0 : list.length();
            rep.append("任务共 ").append(n).append(" 条，今日已完成 ")
                    .append(qd.optString("finishCount", "?")).append('\n');

            int done = 0, skip = 0, fail = 0;
            for (int i = 0; i < n; i++) {
                JSONObject task = list.optJSONObject(i);
                if (task == null) continue;
                JSONObject tp = task.optJSONObject("taskParams");
                String title = optTitle(task);
                String deliveryId = tp == null ? "" : tp.optString("deliveryId", "");
                String status = task.optString("status", "");
                if (deliveryId.length() == 0) continue;

                int maxTimes = Math.max(1, progInt(task, "maxTimes", 1));
                int times = progInt(task, "times", 0);
                boolean capped = progBool(task, "reachLimit") || times >= maxTimes;
                // 循环任务（maxTimes>1）在没做满前不能按 COMPLETE 跳过：
                // 服务端中途也可能回 COMPLETE，真正的判据是 times/needTimes/reachLimit
                if ("COMPLETE".equals(status) && capped) {
                    skip++;
                    continue;
                }
                String lvlKey = "cashsign:" + deliveryId;
                // 循环任务的当日额度 = maxTimes（服务端自己也只有这么多次），单次任务保持 2
                int cap = Math.min(Math.max(2, maxTimes), ROUNDS_MAX);
                if (LvlLedger.skipShared(ctx, lvlKey, cap)) {
                    rep.append("· ").append(title).append(" 当日已推进 ").append(cap)
                            .append(" 次，跳过\n");
                    skip++;
                    continue;
                }
                String msg = advanceRounds(ctx, task, tp, scene, lvlKey, cap);
                if (msg.startsWith("OK")) {
                    done++;
                    rep.append("✓ ").append(title).append(' ').append(msg).append('\n');
                } else if (msg.startsWith("SKIP")) {
                    skip++;
                    rep.append("· ").append(title).append(' ')
                            .append(msg.substring(4).trim()).append('\n');
                } else {
                    fail++;
                    rep.append("✗ ").append(title).append(' ').append(msg).append('\n');
                }
                sleep(1100 + RND.nextInt(900)); // 任务间节奏抖动，避免固定间隔特征
            }
            // 循环任务单独回显一次进度（times/maxTimes 是服务端权威口径，别只看 status）
            StringBuilder pg = new StringBuilder();
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject t = list.optJSONObject(i);
                if (t == null) continue;
                String pt = progText(t);
                if (pt.length() == 0) continue;
                if (pg.length() > 0) pg.append(" · ");
                pg.append(shortTitle(t)).append(' ').append(pt);
            }
            if (pg.length() > 0) rep.append("循环任务进度：").append(clip(pg.toString())).append('\n');
            rep.append("小结：推进 ").append(done).append(" · 跳过 ").append(skip)
                    .append(" · 失败 ").append(fail).append('\n');
            return finish(ctx, rep, t0, "rh_tasks_cashsign.txt", "[cashsign] claim");
        } catch (Throwable t) {
            rep.append("异常: ").append(t).append('\n');
            return finish(ctx, rep, t0, "rh_tasks_cashsign.txt", "[cashsign] claim");
        } finally {
            claiming = false;
        }
    }

    /**
     * 推进一个任务；循环任务（maxTimes>1）按轮次做满。
     *
     * 每轮都是一次完整的 receive→(push/trigger)→award，轮间必须重查 progress：
     *   times 未到 maxTimes、reachLimit=false、status 不是 COMPLETE 才继续。
     * 每轮单独过 LVL 门并计数（cap 由调用方按 maxTimes 放宽），失败不重打——
     * 失败重打只会加深风控，留给次日或手动。
     */
    private static String advanceRounds(Context ctx, JSONObject task, JSONObject tp,
                                        String scene, String lvlKey, int cap) {
        JSONObject t = task;
        JSONObject p = tp;
        String id = tp == null ? "" : tp.optString("deliveryId", "");
        // status=COMPLETE 但次数没满：服务端没放行下一轮（H5 此时同样点不动），本轮无事可做
        if ("COMPLETE".equals(task.optString("status", ""))
                && !progBool(task, "reachLimit")
                && progInt(task, "times", 0) < Math.max(1, progInt(task, "maxTimes", 1))) {
            log("[cashsign] " + id + " 进度 " + progText(task) + " 但 status=COMPLETE，服务端未放行下一轮");
            return "SKIP 进度 " + progText(task) + "（服务端未放行下一轮）";
        }
        String last = "";
        int rounds = 0;
        while (rounds < ROUNDS_MAX) {
            if (LvlLedger.skipShared(ctx, lvlKey, cap)) break;
            last = advanceOne(ctx, t, p, scene);
            LvlLedger.bumpShared(ctx, lvlKey, cap);
            if (!last.startsWith("OK")) return last + tail(t, rounds);
            rounds++;
            int maxTimes = Math.max(1, progInt(t, "maxTimes", 1));
            if (maxTimes <= 1) break;          // 单次任务一轮即完
            sleep(1500L + RND.nextInt(1200));
            JSONObject t2 = findTask(ctx, scene, id);
            if (t2 == null) break;
            int mt2 = Math.max(maxTimes, progInt(t2, "maxTimes", maxTimes));
            int ti2 = progInt(t2, "times", rounds);
            t = t2;
            if (ti2 >= mt2) break;             // 做满了
            if (progBool(t2, "reachLimit")) break;
            if ("COMPLETE".equals(t2.optString("status", ""))) {
                // 次数没满但服务端锁了下限：今天到此为止，明天再续
                log("[cashsign] " + id + " 次数 " + ti2 + "/" + mt2 + " 但 status=COMPLETE，停止本轮");
                break;
            }
            p = t2.optJSONObject("taskParams");
            if (p == null) p = new JSONObject();
        }
        return last + tail(t, rounds);
    }

    /** 多轮/循环任务补一句「· 3 轮 · 3/3」；单次任务且一轮时不加噪音 */
    private static String tail(JSONObject t, int rounds) {
        String prog = progText(t);
        if (rounds <= 1 && prog.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        if (rounds > 1) sb.append(" · ").append(rounds).append(" 轮");
        if (prog.length() > 0) sb.append(" · ").append(prog);
        return sb.toString();
    }

    /** 单任务推进一轮：按 status 决定调哪个接口，最多推进到 AWARDING 并领掉 */
    private static String advanceOne(Context ctx, JSONObject task, JSONObject tp, String scene) {
        try {
            JSONObject p = tp == null ? new JSONObject() : tp;
            String status = task.optString("status", "");

            if ("INIT".equals(status)) {
                JSONObject r = call(ctx, API_RECEIVE, p.toString(), T_ACTION);
                String e = errOf(r);
                if (!"success".equals(e)) return "领取失败 " + e;
                status = "ACCEPTED";
                sleep(900 + RND.nextInt(600));
            }

            if ("ACCEPTED".equals(status)) {
                AdSpec spec = AdSpec.parse(task);
                if (spec != null) {
                    // 广告类任务：trigger 恒被 REQUEST_SOURCE_REJECT 拒，只能走 ad.event.push
                    String e = adComplete(ctx, spec);
                    if (e != null) return e;
                    // push 只是把「完成事件」交给服务端，任务状态不是同步翻转的，必须轮询确认
                    JSONObject t2 = waitAdVerdict(ctx, scene,
                            p.optString("deliveryId", ""), AD_TURN_WAIT);
                    String st2 = t2 == null ? "" : t2.optString("status", "");
                    if (t2 != null) {
                        JSONObject np = t2.optJSONObject("taskParams");
                        if (np != null) p = np;
                    }
                    if ("AWARDING".equals(st2)) {
                        status = st2;
                    } else if ("COMPLETE".equals(st2)) {
                        // 服务端直接给了完成态（单次任务常见），没有可领的奖励
                        return "OK 已完成（上报直通）";
                    } else {
                        // 状态没翻转：先试一次领奖（服务端可能已按 push 置为可领，query 只是滞后），
                        // 领不到才算跳过——不按失败记，避免下一轮对同一 token 重打
                        String aw = awardQuiet(ctx, p, scene);
                        if (aw != null) return aw;
                        return "SKIP 上报已发，状态未翻转（"
                                + (st2.length() == 0 ? "未知" : st2) + "）";
                    }
                } else {
                    // trigger 只认三字段：带 fromToken/samplingRate 会被服务端按参数非法拒
                    JSONObject body = new JSONObject();
                    body.put("deliveryId", p.optString("deliveryId", ""));
                    body.put("implId", p.optString("implId", ""));
                    body.put("sceneId", p.optString("sceneId", scene));
                    JSONObject r = call(ctx, API_TRIGGER, body.toString(), T_ACTION);
                    String e = errOf(r);
                    if (!"success".equals(e)) return "完成上报失败 " + e;
                    JSONObject model = r.optJSONObject("data") == null ? null
                            : r.optJSONObject("data").optJSONObject("model");
                    if (model != null) {
                        // 回包 taskParams.implId 末段 +1（_0 → _1），领奖必须用新值
                        JSONObject np = model.optJSONObject("taskParams");
                        if (np != null) p = np;
                        status = model.optString("status", "AWARDING");
                    } else {
                        status = "AWARDING";
                    }
                }
                sleep(900 + RND.nextInt(600));
            }

            if ("AWARDING".equals(status)) {
                JSONObject body = new JSONObject();
                body.put("sceneId", p.optString("sceneId", scene));
                body.put("deliveryId", p.optString("deliveryId", ""));
                body.put("implId", p.optString("implId", ""));
                body.put("awardIndex", p.optString("awardIndex", "1"));
                JSONObject r = call(ctx, API_AWARD, body.toString(), T_ACTION);
                String e = errOf(r);
                String em = errMsgOf(r);
                if ("success".equals(e) || em.indexOf("AWARD_REPEAT") >= 0) {
                    return "OK 红包+" + awardCount(r) + "个";
                }
                return "领红包失败 " + e + " " + em;
            }
            if ("COMPLETE".equals(status)) return "OK 已完成";
            return "状态未识别 " + status;
        } catch (Throwable t) {
            return "异常 " + t;
        }
    }

    /**
     * 兜底领奖：状态轮询超时后仍试一次 scene.award。
     * 领到返回 "OK 红包+N个"，没领到返回 null（由调用方按 SKIP 记，不当失败）。
     */
    private static String awardQuiet(Context ctx, JSONObject p, String scene) {
        try {
            JSONObject body = new JSONObject();
            body.put("sceneId", p.optString("sceneId", scene));
            body.put("deliveryId", p.optString("deliveryId", ""));
            body.put("implId", p.optString("implId", ""));
            body.put("awardIndex", p.optString("awardIndex", "1"));
            JSONObject r = call(ctx, API_AWARD, body.toString(), T_ACTION);
            String e = errOf(r);
            if ("success".equals(e) || errMsgOf(r).indexOf("AWARD_REPEAT") >= 0) {
                return "OK 红包+" + awardCount(r) + "个";
            }
        } catch (Throwable t) {
            log("[cashsign] awardQuiet err: " + t);
        }
        return null;
    }

    /* ---------------- ①-b 广告类任务（视频 / 电商商城） ---------------- */

    /**
     * 广告任务完成上报。两类，判据全在 assets.action 里：
     *  ① 视频类：action 内嵌 adEventPush（%7B...%7D），原样 push 即可，countdown 是契约字段；
     *  ② 电商商城类：action 只有 adPositionCode/scenarioId/sourceType，token 由 ad.query 现取，
     *     等够 rewardDuration → event.query 预检 → event.push 上报。
     *
     * 电商这条线全程协议，不拉起任何页面：拉起 fleamarket://showAds 会落到「闲鱼已是最新版」
     * 兜底页 / H5 浏览页，就是用户反馈的自动跳转。ad.query 直发的 token 服务端认，
     * 只是「首次 push 早于对账窗口会回 FAIL_BIZ_SERVER_ERROR，30s 后同一 token 再推即成功」
     * （2026-11-29 米9 日志：10:04:51 失败 → 10:05:21 成功），所以必须带延时重试。
     *
     * @return null 成功；非 null 为失败文案
     */
    private static String adComplete(Context ctx, AdSpec spec) {
        if (spec.inlinePush != null) {
            JSONObject r = call(ctx, API_AD_PUSH, spec.inlinePush.toString(), T_ACTION);
            String e = errOf(r);
            // 已到上限/重复上报 = 服务端已认账，不算失败
            if (!"success".equals(e) && !alreadyCounted(e)) return "视频上报失败 " + e;
            return null;
        }
        return ecMallPure(ctx, spec);
    }

    /**
     * 电商商城类：纯协议闭环。
     *   ad.query(code, extra{scenarioId,sourceType}) → 取一次性 token
     *   → 已 used 则重取一把（当日额度耗尽时第二次仍 used，直接放弃）
     *   → 等 rewardDuration 秒（少一秒都会被判未浏览）
     *   → event.query 预检（只记录，不拦）
     *   → event.push 四字段，失败按 30s 间隔重试，最多 AD_PUSH_TRIES 发
     *
     * 只发四字段：adPositionCode / eventType / token / implId。多带 countdown、duration
     * 会被服务端当参数非法直接 FAIL_BIZ_SERVER_ERROR。
     */
    private static String ecMallPure(Context ctx, AdSpec spec) {
        JSONObject push = null;
        int dur = 20;
        String lastQ = "";
        // 最多换两把 token：第一把可能已被页面/上一轮消费
        for (int i = 0; i < 2; i++) {
            JSONObject qo = adQuery(ctx, spec);
            lastQ = briefRet(qo);
            if (qo == null || !"success".equals(errOf(qo))) {
                return "商城 ad.query " + (lastQ.length() == 0 ? errOf(qo) : lastQ);
            }
            push = pickPush(qo, spec.code);
            if (push == null) return "商城 ad.query 未下发 token（" + lastQ + "）";
            dur = push.optInt("_dur", 20);
            push.remove("_dur");
            if (dur < AD_BROWSE_MIN) dur = AD_BROWSE_MIN;
            if (dur > AD_BROWSE_MAX) dur = AD_BROWSE_MAX;
            String token = push.optString("token", "");
            if (!eventUsed(ctx, push)) {
                if (isTokenUsed(token)) {
                    log("[cashsign] 商城 token 重复下发 " + maskToken(token) + "，重取");
                    push = null;
                    sleep(1200L + RND.nextInt(600));
                    continue;
                }
                break;
            }
            // used=true：这把 token 已经用掉了（可能是页面自己推过），换一把再来
            log("[cashsign] 商城 token 已消费 " + maskToken(token) + "，重取");
            markTokenUsed(token);
            push = null;
            sleep(1500L + RND.nextInt(800));
        }
        if (push == null) return "商城 token 当日已消费";
        markTokenUsed(push.optString("token", ""));

        // 停留时长是服务端校验项（rewardDuration），少一秒都可能被判未浏览
        sleep(dur * 1000L + 2000L + RND.nextInt(800));

        String last = "";
        for (int i = 0; i < AD_PUSH_TRIES; i++) {
            JSONObject r = call(ctx, API_AD_PUSH, push.toString(), T_ACTION);
            String e = errOf(r);
            String em = errMsgOf(r);
            last = e + (em.length() == 0 ? "" : " " + em);
            if ("success".equals(e) || alreadyCounted(e)) return null;
            // 下列错误重推同一 token 也没用，早退省时间也省风控计数
            if (e.indexOf("TOKEN") >= 0 || e.indexOf("PARAM") >= 0
                    || e.indexOf("SIGN") >= 0) {
                return "商城上报失败 " + last;
            }
            if (i == AD_PUSH_TRIES - 1) break;
            sleep(AD_PUSH_GAP);
        }
        return "商城上报失败 " + last;
    }

    /** ad.query：code + extra{scenarioId,sourceType}，extra 必须是字符串化的 JSON */
    private static JSONObject adQuery(Context ctx, AdSpec spec) {
        try {
            JSONObject extra = new JSONObject();
            extra.put("scenarioId", spec.scenarioId == null ? "" : spec.scenarioId);
            extra.put("sourceType", spec.sourceType == null ? "FEEDS_SLOT" : spec.sourceType);
            JSONObject body = new JSONObject();
            body.put("code", spec.code);
            body.put("extra", extra.toString());
            return call(ctx, API_AD_QUERY, body.toString(), T_ACTION);
        } catch (Throwable t) {
            log("[cashsign] ad.query err: " + t);
            return null;
        }
    }

    /** event.query 预检：data.used=true 说明这把 token 已被上报过 */
    private static boolean eventUsed(Context ctx, JSONObject push) {
        try {
            JSONObject body = new JSONObject();
            body.put("adPositionCode", push.optString("adPositionCode", ""));
            body.put("eventType", push.optString("eventType", "award"));
            body.put("token", push.optString("token", ""));
            body.put("implId", push.optString("implId", ""));
            JSONObject r = call(ctx, API_AD_EVENT_QUERY, body.toString(), T_ACTION);
            JSONObject d = r == null ? null : r.optJSONObject("data");
            return d != null && "true".equalsIgnoreCase(d.optString("used", ""));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 轮询 scene.query 直到该任务脱离 ACCEPTED（或超时），返回最新任务对象。
     * 广告上报的状态翻转不是同步的，直接拿 query 结果当判据会把刚推成功的任务误判成失败。
     */
    private static JSONObject waitAdVerdict(Context ctx, String scene, String deliveryId,
                                           long waitMs) {
        long end = System.currentTimeMillis() + waitMs;
        JSONObject last = null;
        while (System.currentTimeMillis() < end) {
            sleep(1500L + RND.nextInt(600));
            JSONObject t = findTask(ctx, scene, deliveryId);
            if (t == null) continue;
            last = t;
            String st = t.optString("status", "");
            if (!"ACCEPTED".equals(st) && !"INIT".equals(st)) return t;
        }
        return last;
    }

    /**
     * 从 ad.query 回包挑出 adPositionCode 匹配的那条 adEventPush，附 _dur（停留秒数）。
     * token 可能在两个位置：attributes.taskConfig.<块>.adEventPush 里（完整四字段），
     * 或直接平铺在 data.token/data.implId（老版本回包）。两路都认。
     */
    private static JSONObject pickPush(JSONObject resp, String code) {
        try {
            JSONObject d = resp == null ? null : resp.optJSONObject("data");
            if (d == null) return null;
            String attrs = d.optString("attributes", "");
            if (attrs.length() > 0) {
                JSONObject a = new JSONObject(attrs);
                JSONObject tc = a.optJSONObject("taskConfig");
                Iterator<String> it = tc == null ? null : tc.keys();
                while (it != null && it.hasNext()) {
                    JSONObject blk = tc.optJSONObject(it.next());
                    JSONObject pb = blk == null ? null : blk.optJSONObject("adEventPush");
                    if (pb == null) continue;
                    if (code.length() > 0 && !code.equals(pb.optString("adPositionCode", ""))) {
                        continue;
                    }
                    String token = pb.optString("token", "");
                    if (token.length() == 0) continue;
                    return pushBody(pb, token, blk.optInt("rewardDuration", 20));
                }
            }
            String token = d.optString("token", "");
            if (token.length() > 0) {
                JSONObject pb = d.optJSONObject("adEventPush");
                return pushBody(pb == null ? d : pb, token, d.optInt("rewardDuration", 20));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 只保留服务端认的四字段，附本地 _dur（调用方用完即删，不上报） */
    private static JSONObject pushBody(JSONObject src, String token, int dur) throws Exception {
        JSONObject out = new JSONObject();
        out.put("adPositionCode", src.optString("adPositionCode", ""));
        out.put("eventType", src.optString("eventType", "award"));
        out.put("token", token);
        out.put("implId", src.optString("implId", ""));
        out.put("_dur", dur);
        return out;
    }


    /** 上报返回这些错说明服务端已经记过这笔：商城页自身的 reporter / 上一次重试 */
    private static boolean alreadyCounted(String err) {
        return err != null && (err.indexOf("REACH_UPPER_LIMIT") >= 0
                || err.indexOf("AWARD_REPEAT") >= 0);
    }

    private static synchronized boolean isTokenUsed(String token) {
        return USED_TOKENS.contains(token);
    }

    /** token 是一次的会话凭据：日志里只留头 4 位 + 长度，完整值不落盘 */
    private static String maskToken(String token) {
        if (token == null) return "null";
        if (token.length() <= 4) return "***(" + token.length() + ")";
        return token.substring(0, 4) + "***(" + token.length() + ")";
    }

    /** 记一笔已消费 token，超出上限丢最旧的（任务量一天十几条，64 足够覆盖一轮） */
    private static synchronized void markTokenUsed(String token) {
        USED_TOKENS.add(token);
        while (USED_TOKENS.size() > USED_TOKENS_MAX) {
            Iterator<String> it = USED_TOKENS.iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
    }

    /** 按 deliveryId 重查单任务（推完拿新的 taskParams.implId，或确认已 AWARDING） */
    private static JSONObject findTask(Context ctx, String scene, String deliveryId) {
        try {
            JSONObject q = call(ctx, API_QUERY, "{\"sceneId\":\"" + scene + "\"}", T_QUERY);
            JSONObject d = q == null ? null : q.optJSONObject("data");
            JSONArray list = d == null ? null : d.optJSONArray("model");
            if (list == null) return null;
            for (int i = 0; i < list.length(); i++) {
                JSONObject t = list.optJSONObject(i);
                JSONObject tp = t == null ? null : t.optJSONObject("taskParams");
                if (tp != null && deliveryId.equals(tp.optString("deliveryId", ""))) return t;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 拆 fleamarket://showAds?... 的 query 参数（值做 URL 解码） */
    private static Map<String, String> parseAction(String action) {
        Map<String, String> m = new HashMap<>();
        if (action == null) return m;
        int q = action.indexOf('?');
        if (q < 0) return m;
        for (String kv : action.substring(q + 1).split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String k = kv.substring(0, eq);
            String v = kv.substring(eq + 1);
            try {
                v = URLDecoder.decode(v, "UTF-8");
            } catch (Throwable ignored) {
            }
            m.put(k, v);
        }
        return m;
    }

    /**
     * 广告任务规格：视频类带 inlinePush；商城类带 code + scenarioId + sourceType。
     * 判据只看 action 里的 adType：rewardVideo/内嵌 adEventPush 走视频线，ecMall 走 ad.query 线。
     * 不含 showAds 的 action（h5 页、签到等）不是广告任务，返回 null 由 trigger 线处理。
     */
    private static final class AdSpec {
        String code;
        String scenarioId;
        String sourceType;
        JSONObject inlinePush;

        static AdSpec parse(JSONObject task) {
            try {
                JSONObject assets = task.optJSONObject("assets");
                String action = assets == null ? "" : assets.optString("action", "");
                if (action.indexOf("showAds") < 0) return null;
                Map<String, String> q = parseAction(action);
                AdSpec s = new AdSpec();
                String inline = q.get("adEventPush");
                if (inline != null && inline.length() > 0) {
                    s.inlinePush = new JSONObject(inline); // 视频类：countdown 是契约字段，原样带上
                    return s;
                }
                String code = q.get("adPositionCode");
                if (code == null || code.length() == 0) return null;
                s.code = code;
                s.scenarioId = q.get("scenarioId");
                s.sourceType = q.get("sourceType");
                return s;
            } catch (Throwable t) {
                return null;
            }
        }
    }

    /* ---------------- ② 自动开红包 ---------------- */
    /**
     * 查 redEnvNum → 循环 open 直到归零。
     * 每 5 次重查一次 main 校准（open 回包不带剩余数，本地递减会与服务端漂移）。
     * @return 报告全文（落盘 rh_tasks_cashopen.txt）
     */
    public static String runOpen(Context ctx) {
        if (opening) return "SKIP busy";
        opening = true;
        long t0 = System.currentTimeMillis();
        RhReport rep = new RhReport();
        try {
            rep.append("现金签到·自动开红包\n");
            // asac 必须是本次会话捕获值：包内没有固定 asac，缺了就直说，不发缺参请求
            String asac = asacOf();
            if (asac == null || asac.length() == 0) {
                rep.append("未捕获 asac：先在闲鱼里打开一次天天红包页（或让它跑一次请求），再执行\n");
                return finish(ctx, rep, t0, "rh_tasks_cashopen.txt", "[cashsign] open");
            }
            int left = queryRedEnvNum(ctx);
            if (left < 0) {
                rep.append("查询剩余红包个数失败（main 超时）\n");
                return finish(ctx, rep, t0, "rh_tasks_cashopen.txt", "[cashsign] open");
            }
            rep.append("剩余红包 ").append(left).append(" 个\n");
            if (left == 0) {
                rep.append("无需开红包\n");
                return finish(ctx, rep, t0, "rh_tasks_cashopen.txt", "[cashsign] open");
            }

            int opened = 0, failed = 0;
            long total = 0L;
            String openBody = "{\"asac\":\"" + asac + "\"}"; // 复用同一份 body，避免循环里重复拼串
            int guard = Math.min(left, OPEN_MAX);
            for (int i = 0; i < guard; i++) {
                JSONObject r = call(ctx, API_OPEN, openBody, T_ACTION);
                String e = errOf(r);
                if (!"success".equals(e)) {
                    failed++;
                    rep.append("✗ 第 ").append(i + 1).append(" 次失败: ").append(briefRet(r)).append('\n');
                    // 频控/网络类失败退避一次再试；连续 2 次失败收手，别把风控打穿
                    if (failed >= 2) break;
                    sleep(2600L + RND.nextInt(1200));
                    continue;
                }
                opened++;
                JSONObject d = r.optJSONObject("data");
                if (d != null) {
                    long amt = parseLong(d.optString("amount", "0"));
                    total += amt;
                    rep.append("· 开出 ").append(d.optString("amount", "?"))
                            .append("（账户 ").append(d.optString("accountNo", "?")).append("）\n");
                }
                if ((i + 1) % 5 == 0) {
                    int now = queryRedEnvNum(ctx);
                    if (now >= 0) {
                        rep.append("  ↻ 校准剩余 ").append(now).append(" 个\n");
                        if (now == 0) break;
                    }
                }
                sleep(1200L + RND.nextInt(900));
            }

            int tail = queryRedEnvNum(ctx);
            rep.append("已开 ").append(opened).append(" 个，合计 ").append(total)
                    .append("，剩余 ").append(tail < 0 ? "?" : String.valueOf(tail)).append(" 个\n");
            return finish(ctx, rep, t0, "rh_tasks_cashopen.txt", "[cashsign] open");
        } catch (Throwable t) {
            rep.append("异常: ").append(t).append('\n');
            return finish(ctx, rep, t0, "rh_tasks_cashopen.txt", "[cashsign] open");
        } finally {
            opening = false;
        }
    }

    /** main 接口取 redEnvNum；失败返回 -1 */
    static int queryRedEnvNum(Context ctx) {
        try {
            JSONObject r = call(ctx, API_MAIN, "{\"asac\":\"" + asacOf() + "\"}", T_QUERY);
            if (r == null) return -1;
            JSONObject d = r.optJSONObject("data");
            if (d == null) return -1;
            if (d.has("redEnvNum")) return d.optInt("redEnvNum", 0);
            return -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 状态条文案：读最近一次落盘报告的末行（UI 面板用，不产生任何请求） */
    public static String stateText(Context ctx, boolean openLine) {
        try {
            String name = openLine ? "rh_tasks_cashopen.txt" : "rh_tasks_cashsign.txt";
            String txt = readReport(ctx, name);
            if (txt == null || txt.length() == 0) return openLine ? "今日未开" : "今日未领";
            String[] lines = txt.split("\n");
            // 报告的末行恒是「耗时 Ns」，对面板没意义，按优先级挑真正有信息的那一行：
            // 领红包看"小结：推进…"，开红包看"已开 N 个…剩余 X 个"
            String fallback = null;
            for (int i = lines.length - 1; i >= 0; i--) {
                String s = lines[i].trim();
                if (s.length() == 0) continue;
                int sp = s.indexOf(' ');
                String body = sp > 0 && sp <= 9 ? s.substring(sp + 1) : s;
                if (body.startsWith("耗时")) continue;
                if (fallback == null) fallback = body;
                boolean hit = openLine
                        ? (body.startsWith("已开") || body.startsWith("剩余红包")
                            || body.startsWith("无需开红包") || body.startsWith("查询剩余"))
                        : (body.startsWith("小结：") || body.startsWith("任务共")
                            || body.startsWith("查询失败") || body.startsWith("查询任务清单超时"));
                if (hit) return clip(body);
            }
            return fallback == null ? "今日未执行" : clip(fallback);
        } catch (Throwable t) {
            return "状态未知";
        }
    }

    /** 面板一行放不下，超长截断（保留尾部更关键的"剩余 X 个"） */
    private static String clip(String body) {
        if (body.length() <= 30) return body;
        return body.substring(0, 29) + "…";
    }


    /* ---------------- 通道与工具 ---------------- */

    /**
     * 走标准 mtopsdk（ApiMtop.fire）+ 响应文件轮询。
     * asac 同时进 data 与 header：H5 是 ext_headers.asac + data.asac 双份，缺任一份都可能被拒。
     */
    private static JSONObject call(Context ctx, String api, String dataJson, long timeout) {
        try {
            Map<String, String> hdr = new HashMap<>();
            String asac = asacOf();
            if (asac != null && asac.length() > 0) hdr.put("asac", asac);
            return RhCashClaim.callMtop(ctx, api, "1.0", dataJson, hdr, null, timeout);
        } catch (Throwable t) {
            log("[cashsign] call " + api + " fail: " + t);
            return null;
        }
    }

    /** 场景 ID：配置优先，空则用默认 7066 */
    static String sceneOf() {
        try {
            ConfigManager cfg = ConfigManager.load();
            if (cfg != null && cfg.cashSignScene != null && cfg.cashSignScene.trim().length() > 0) {
                return cfg.cashSignScene.trim();
            }
        } catch (Throwable ignored) {
        }
        return "7066";
    }

    /**
     * asac：配置 > 运行时捕获（RhLocationContext，来自闲鱼自产请求并持久化到 rh_loc.json）。
     * 都没有 → 返回 null，由调用方判空后放弃，不发缺参请求（缺参请求会记账进风控）。
     */
    static String asacOf() {
        try {
            ConfigManager cfg = ConfigManager.load();
            if (cfg != null && cfg.cashSignAsac != null && cfg.cashSignAsac.trim().length() > 0) {
                return cfg.cashSignAsac.trim();
            }
        } catch (Throwable ignored) {
        }
        try {
            String a = RhLocationContext.asac();
            if (a != null && a.trim().length() > 0) return a.trim();
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 会话 asac 是否可用（面板/报告文案用） */
    static boolean hasAsac() {
        String a = asacOf();
        return a != null && a.length() > 0;
    }

    private static String errOf(JSONObject r) {
        if (r == null) return "NO_RESP";
        JSONObject d = r.optJSONObject("data");
        if (d != null && d.has("errorCode")) return d.optString("errorCode", "");
        String ret = briefRet(r);
        return ret.startsWith("SUCCESS") ? "success" : ret;
    }

    private static String errMsgOf(JSONObject r) {
        if (r == null) return "";
        JSONObject d = r.optJSONObject("data");
        return d == null ? "" : d.optString("errorMsg", "");
    }

    /** 领奖回包里的红包个数：rewards[0].result.ownCount，退 finalCount */
    private static String awardCount(JSONObject r) {
        try {
            JSONObject m = r.optJSONObject("data").optJSONObject("model");
            JSONArray rw = m == null ? null : m.optJSONArray("rewards");
            if (rw == null || rw.length() == 0) return "?";
            JSONObject res = rw.optJSONObject(0).optJSONObject("result");
            if (res == null) return "?";
            String c = res.optString("ownCount", "");
            if (c.length() == 0) c = res.optString("finalCount", "?");
            return c;
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String optTitle(JSONObject task) {
        JSONObject a = task.optJSONObject("assets");
        String t = a == null ? "" : a.optString("title", "");
        return t.length() == 0 ? ("任务" + task.optString("id", "")) : t;
    }

    private static String briefRet(JSONObject r) {
        if (r == null) return "NO_RESP";
        JSONArray ret = r.optJSONArray("ret");
        if (ret == null || ret.length() == 0) return "NO_RET";
        return ret.optString(0, "");
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** 报告落盘：持久区（files）为主，cache 一份给 UI 老读取路径兜底 */
    private static String finish(Context ctx, RhReport rep, long t0, String name, String tag) {
        rep.append("耗时 ").append((System.currentTimeMillis() - t0) / 1000L).append("s\n");
        String all = rep.toString();
        boolean ok = false;
        try {
            File dir = RhRuntime.persistDir(ctx);
            if (dir != null) {
                FileWriter w = new FileWriter(new File(dir, name), false);
                w.write(all);
                w.close();
                ok = true;
            }
        } catch (Throwable t) {
            log(tag + " write persist fail: " + t);
        }
        try {
            File c = RhRuntime.cacheDir();
            if (c != null) {
                FileWriter w = new FileWriter(new File(c, name), false);
                w.write(all);
                w.close();
            }
        } catch (Throwable ignored) {
        }
        if (!ok) log(tag + " REPORT NOT PERSISTED: " + name);
        log(all);
        return all;
    }

    private static String readReport(Context ctx, String name) {
        try {
            File dir = RhRuntime.persistDir(ctx);
            if (dir != null) {
                File f = new File(dir, name);
                if (f.exists() && f.length() > 0) return readAll(f);
            }
        } catch (Throwable ignored) {
        }
        try {
            File c = RhRuntime.cacheDir();
            if (c != null) {
                File f = new File(c, name);
                if (f.exists()) return readAll(f);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String readAll(File f) {
        try {
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            in.read(b);
            in.close();
            return new String(b, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
