# 现金签到导致闲鱼自动跳转浏览页 — 代码分析报告

- 分析对象：`1.5.75 (56)`，闲鱼 `7.29.20 (531)`，真机 M2102K1AC / Android 14
- 分析日期：2026-11-29
- 结论性质：仅分析，未改动任何代码
- 证据来源：`/sdcard/Android/data/com.taobao.idlefish/files/zhushou_run_2026.11.29.log`、`rh_apiproto.jsonl`、源码

---

## 一、结论

不是单一 bug，是三条独立原因叠在一起，才会出现"打开闲鱼自己跳到浏览页"：

| # | 原因 | 代码位置 | 性质 |
|---|------|----------|------|
| 1 | 电商商城类任务在协议侧拿不到 token，必须让闲鱼自己真实曝光一次，模块于是主动拉起页面 | `RhCashSignTask.java:422`、`:445-499` | 功能设计（当前实现的前提） |
| 2 | 自启**没有"当日已跑"闸**，每次引擎初始化都会重跑一遍；开关默认开 | `TaskRegistry.java:88`、`RhCashSignTask.java:142-173`、`ConfigManager.java:85,87,279,280` | 缺陷 |
| 3 | Activity 引用被过早清空 → 后续商城任务拿不到前台，走 deep link 兜底 → 起 H5 兜底页 | `RhTopActivity.java:34-37`、`RhCashSignTask.java:487-494` | 缺陷（老代码已踩过同一个坑） |

第 3 条最直接对应用户看到的现象。`RhCoinTask.java:254-255` 里有一行 2026-11-11 的现场取证注释：

```
// 不再 startActivity —— 拉起 fleamarket://showAds 会落到「闲鱼已是最新版」兜底页，
// 就是用户反馈的自动跳转（2026-11-11 现场取证）
```

币任务当初就是因为这个现象把 startActivity 整条删掉，改成纯协议。现金签到的新代码又把同样的兜底路径写了回来。

---

## 二、真机证据（2026-11-29 当日）

### 2.1 时间线

| 时间 | 日志 | 含义 |
|------|------|------|
| 09:58:52.037 | `[token] vault loaded` / `report-server enter` | 闲鱼冷启动，模块初始化 |
| 09:59:02.781 | `[lvl] shared bump cashsign:74175 -> 1/2` | 现金签到自启起跑（8s 延迟后） |
| 09:59:21.865 | `[mtop-req] api = mtop.taobao.idle.play.ad.query` | 商城页被拉起后自己发查询 |
| 09:59:21.876 | `[cashsign] interceptRouterShowAds -> true` | **第 1 次起页**（105884 搜一搜） |
| 09:59:25.760 / 27.822 | `WebHybridActivity visibility 4 → 0` | H5 页面可见，盖在用户当前页上 |
| 09:59:59.669 / 59.7 | `WebHybridActivity visibility 4` / `onDestroy` | H5 关闭，停留约 32s |
| 10:00:37.749 | `[cashsign] interceptRouterShowAds -> true` | **第 2 次起页**（106038 逛商城 20s） |
| 10:00:41.325 | `WebHybridActivity visibility 0` | H5 可见 |
| 10:01:07.152 | `[cashsign] no top activity, skip router` | 拿不到前台 Activity，跳过 router |
| 10:01:08.108 | `[wvp] capture ... @ com.taobao.idlefish.webview.WebHybridActivity` | **第 3 次起页：deep link 兜底，直接开 H5** |
| 12:33:51.953 | `[cashsign] interceptRouterShowAds -> true` | **第 4 次起页**（进程 12:33:43 重新初始化后重跑） |
| 12:34:17.862 | `[cashsign] interceptRouterShowAds -> true` | **第 5 次起页** |

### 2.2 统计

- 当天自动起页 **5 次**，全部由现金签到触发，没有一次是用户点击；
- 触发它的运行有 **2 轮**：09:59（冷启动后 8s）、12:33（引擎重新初始化后）；
- 第 3 次是兜底路径，页面不是商城而是 H5 兜底页 —— 与 `RhCoinTask` 注释描述完全一致；
- 起页到关闭约 32s，其中 20s 是 `rewardDuration` 停留，其余是等 token 与缓冲。

### 2.3 页面类型

三条 ecMall 任务的 `assets.action`：

```
105884  搜一搜你心仪的宝贝   fleamarket://showAds?platform=csj&adType=ecMall
                            &adPositionCode=xydailycash_searchtask
                            &scenarioId=dailycash_search&sourceType=TASK_SEARCH
106038  逛一逛商城20s        fleamarket://showAds?...adType=ecMall
                            &adPositionCode=xydailycash_recommendtask2
                            &scenarioId=xydailycash_recommend2&sourceType=TASK_RECOMMEND
106037  逛一逛商城15s        fleamarket://showAds?...adType=ecMall
                            &adPositionCode=xydailycash_recommendtask
                            &scenarioId=xydailycash_recommend&sourceType=TASK_RECOMMEND
```

`platform=csj&adType=ecMall` 的落地容器是 `com.taobao.idlefish.webview.WebHybridActivity`（H5），不是原生商城 Activity —— 所以用户看到的是"浏览页/网页"，而不是想象中的半屏广告。

其余 12 条任务不跳页：

| 类型 | 是否有页面动作 |
|------|----------------|
| 浏览/签到类（`scene.receive → trigger → award`） | 无 |
| 视频类（77921 / 81968，`adEventPush` 内嵌，直接 push） | 无 |
| 电商商城类（105884 / 106038 / 106037） | **有，且是唯一跳页来源** |

---

## 三、代码链路

### 3.1 触发：每次引擎初始化都跑

`TaskRegistry.onEngineReady()`（`TaskRegistry.java:88`）无条件调用：

```java
RhCashSignTask.autoRunDaily(appCtx);
```

`autoRunDaily`（`RhCashSignTask.java:142-173`）只做三件事：判进程、判开关、`sleep(8000)` 后跑：

```java
final boolean doClaim = cfg == null || cfg.cashSignClaim;   // 默认 true
final boolean doOpen  = cfg == null || cfg.cashSignOpen;    // 默认 true
...
Thread.sleep(8000L);
if (doClaim) runClaim(ctx);
```

**没有"今日已跑"标记**。同一条自启线上，其它引擎都有：

```
[pond] auto-run already done today, skip
[oliver] auto-run skip: already done today
[game] auto-run skip: already done today
[cash] auto-run skip: terminal today (20261129|done_claim|2|ok=1)
```

只有 cashsign 没有这行 skip。它唯一的节流是 `LvlLedger` 的"每个 deliveryId 当日最多 2 次"，所以：

- 第 1 轮跑完，三条商城任务各记 1/2；
- 进程再次初始化（12:33）→ 额度还剩 1 → 再跑一轮 → **再跳 3 次**；
- 若某条任务失败，明天照样重来。

### 3.2 判定：什么任务会被当成"要起页"

`AdSpec.parse`（`RhCashSignTask.java:622-642`）只认两个条件：

```java
if (action.indexOf("showAds") < 0) return null;   // 必须是 showAds 深链
...
String inline = q.get("adEventPush");
if (inline != null && inline.length() > 0) { s.inlinePush = ...; return s; }  // 视频类：不跳页
String code = q.get("adPositionCode");
if (code == null || code.length() == 0) return null;
s.code = code;   // 电商类：要走起页流程
```

判据里没有平台、没有落地类型、没有"是否需要真实曝光"的区分，只有"含 showAds 且带 adPositionCode"。当前 15 条任务里恰好只有 3 条落进来，但服务端一旦下发新的 showAds 变体（落地到搜索页、商品页、外部浏览器），也会被自动拉起。

### 3.3 执行：起页

`adComplete`（`RhCashSignTask.java:413-437`）在电商分支里先起页，再等 token：

```java
long t0 = System.currentTimeMillis();
if (!launchAds(ctx, spec.action)) return "商城页未拉起（需前台）";
JSONObject push = waitMallPush(spec.code, t0);
```

`launchAds`（`RhCashSignTask.java:445-499`）两条路：

```java
final Activity act = RhTopActivity.get();     // 前台 Activity 弱引用
if (act != null) {
    // 主线程反射 AdsUtil.interceptRouterShowAds(act, action, null, null)
    // 内部 new Handler()，所以 Handler.post + latch.await(6s)
    if (ok[0]) return true;                    // 路由受理即返回
} else {
    log("[cashsign] no top activity, skip router");
}
// 兜底：直接起 deep link
Intent it = Intent.parseUri(action, Intent.URI_INTENT_SCHEME);
it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
ctx.startActivity(it);                         // ← 第 3 次跳页走的就是这条
```

两个问题：

1. `interceptRouterShowAds` 返回 `true` 只代表路由受理，不代表页面可见、也不代表 token 一定能拿到。拿不到 token 时 `waitMallPush` 白等 12s，页面已经跳过一次，任务还记失败。
2. 兜底 deep link 用 Application context 起，没有 `fmfa_csj_mall_session_key` 会话，路由只能落到 H5 兜底页 —— 也就是用户看到的"浏览页"。这正是 `RhCoinTask.java:254` 记录的现象。

### 3.4 为什么会出现 `no top activity`

`RhTopActivity`（`core/RhTopActivity.java`）由 `FishMtopHook` 在 `Activity.onResume` 时写入、在 `onDestroy` 时清理：

```java
public static void clearIf(Activity a) {
    Activity cur = top.get();
    if (cur == null || cur == a) top = new WeakReference<>(null);
}
```

问题在于：**只要被销毁的 Activity 就是当前 top，就无条件清空**，不判断栈里是否还有别的已恢复 Activity，也不判断下面那层会不会重新回调 `onResume`。

日志对得上：第 2 次起页的 H5 在 10:01:05 前后关闭 → `top` 被清空 → 20 秒后第 3 条商城任务（10:01:07）拿到 `null` → 走兜底 → 10:01:08 直接开出 H5。中间没有任何 `onResume` 把 `top` 补回来（H5 是盖在首页上的容器，关闭时首页不一定重新走 `onResume`）。

### 3.5 对照：老代码怎么处理的

`RhCoinTask.java:251-263`：

```java
if (jurl.contains("showAds") && jurl.contains("adType=ecMall")) {
   // 逛一逛类：走广告位协议（ad.query → 等浏览时长 → event.push），
   // 不再 startActivity —— 拉起 fleamarket://showAds 会落到「闲鱼已是最新版」兜底页，
   // 就是用户反馈的自动跳转（2026-11-11 现场取证）
   int got = runEcMallAd(ctx, jurl, tid, label, rep);
```

`runEcMallAd`（`RhCoinTask.java:984-1050`）全程协议：`ad.query(code + extra{scenarioId,sourceType})` → 取 token/implId → 睡 `rewardDuration` → `ad.event.push` 四字段 → 复核 → 领奖。**一次 startActivity 都没有。**

现金签到的电商分支与本路径的差异只有一处：token 来源换成了"真实页面自己发的 ad.query"。当时的理由是协议直发的 token 会被判 `FAIL_BIZ_SERVER_ERROR`（服务端校验曝光会话）。这条结论来自 11-26 的实测，但币任务的同类接口能在纯协议下拿到 token 并 push 成功，说明"必须起页"至少不是全局约束，取决于 `scenarioId / sourceType / adPositionCode` 的组合。

---

## 四、触发条件与频率

| 条件 | 现状 |
|------|------|
| 开关 | `cashSignClaim` 默认 `true`（`ConfigManager.java:85,279`），升级即生效，用户不知情 |
| 触发点 | 每次引擎初始化（冷启动、进程被杀后重建、12:33 那次即属此类） |
| 延迟 | `sleep(8000)`，正好落在用户刚进首页、开始操作的时间窗 |
| 节流 | 仅 `LvlLedger` 每 deliveryId 2 次/日，**无整体日闸** |
| 单次运行起页数 | 3 条 ecMall 各 1 次（循环任务对视频类不重复起页） |
| 单日上限 | 3 × 2 = **6 次** |
| 页面停留 | `rewardDuration`(15/20s) + 1.5s 缓冲 + 等 token 最长 12s ≈ 20~32s |
| 前台判断 | 无（不判屏幕亮灭、不判用户是否在操作、不判当前页是不是首页） |

---

## 五、副作用

1. **主线程阻塞**：`launchAds` 在主线程 `latch.await(6s)`，起页瞬间若路由内部耗时，主线程最长卡 6 秒，用户感知为"卡一下然后跳页"。
2. **白跳**：`interceptRouterShowAds` 返回 true 后若 12s 内没等到 `ad.query` 落盘，任务记"商城未取到 token（未曝光）"，页面白开一次，LVL 已 +1。
3. **打断正在进行的操作**：`RhTopActivity` 存的是"任意前台 Activity"，用户在商品详情页、聊天页时同样会被顶掉。
4. **行为特征**：固定 8s 后连续自动起页 + 每次停留 20s+，从风控视角看是很明显的机器特征。
5. **不影响协议正确性**：页面只是拿 token 的手段，起页失败不影响其它 12 条任务的推进（当天 15 条全部 COMPLETE）。

---

## 六、修复建议（按性价比排序，均未实施）

**A. 删掉 deep link 兜底（最小改动，直接消除"兜底浏览页"）**
`RhCashSignTask.java:490-494` 整段删除；拿不到前台 Activity 就返回失败、记日志、留给下次或手动。这样最坏情况是"这条任务今天不做"，而不是"打开一个无意义的 H5"。

**B. 加当日已跑闸（对齐其它引擎）**
在 `autoRunDaily` 里加 `rh_cashsign_done.txt` 日期标记，与 `[pond]/[oliver]/[game] auto-run already done today` 一致；只有手动 `CASHSIGN` 命令可绕过。这样一天最多 3 次起页，而不是每次进程重建都来一遍。

**C. 起页前加三道判定**
- 屏幕亮（`PowerManager.isInteractive`）
- 前台是闲鱼主界面（`RhTopActivity.get()` 的类名等于 MainActivity/首页容器，而不是任意 Activity）
- 最近 3s 无触摸（`AccessibilityManager` 或拦 `dispatchTouchEvent` 记时间戳）
任一不满足就跳过该条，不降级到 deep link。

**D. 默认关闭 + 明确告知**
`cashSignClaim` 默认改 `false`，UI 开关副标题写清"该功能完成电商任务时会短暂打开商城页"。愿意用的人自己开。

**E. 中期：电商三条改纯协议**
照 `RhCoinTask.runEcMallAd`（`:984-1050`）的形态重试 `ad.query(code, extra{scenarioId, sourceType})` → `ad.event.push` 四字段，验证三条 ecMall 在不起页的情况下能否推进到 `AWARDING`。能通就彻底不跳页；不能通再保留 B+C 的受控起页。这条需要新的一天做实测，今天三条已 COMPLETE，无法复测。

**F. `clearIf` 语义修正**
`RhTopActivity.clearIf` 改成不主动清空（弱引用在 Activity 回收后自然为 `null`），或改成"仅当栈内无其它 resumed Activity 时才清"。这一条同时能减少其它依赖 `RhTopActivity` 的功能拿到 `null` 的概率。

---

## 七、影响面小结

- 用户感知：打开闲鱼 → 约 10 秒后自动跳出商城/网页 → 停留 20~30 秒 → 关闭 → 过一会儿再跳一次；进程重建后再来一轮。
- 功能正确性：不受影响，15 条任务当天照常 COMPLETE。
- 风险点：连续自动起页 + 固定停留时长的行为特征；以及"拿不到 token 也照跳"的无效曝光。
- 最小代价止血：A + B 两条改动即可把"每天最多 6 次、其中包含兜底浏览页"压到"每天最多 3 次、全部走正规路由"。

---

*本报告只做分析，未修改任何源码；如需按 A/B 落地，改动集中在 `RhCashSignTask.autoRunDaily` 与 `launchAds` 两处，`compat_gate` 与 `release_audit` 需重跑。*
