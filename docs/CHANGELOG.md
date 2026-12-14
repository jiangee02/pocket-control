# 改动记录

本文件记录每次提交面向使用者的改动。构建、签名与发布流程见 [开发与发布](开发与发布.md)。

---

## 2026-12-14 · 使用体验与稳定性优化

本次改动集中在「用起来不顺手」的地方：断线重连花屏、点黑边误触、首连卡死几秒、大文件 OOM、拖动跟不上手指、桌面端没有返回键。同时把中继功能整体收进开关，默认关闭。

涉及 11 个文件，+768 / −89 行；随后一次补充提交（`8f5a170`）再修 2 处，见第七节。

| 文件 | 改动 |
| --- | --- |
| `android-app/.../Pref.kt` | 中继开关、SecureRandom 随机源 |
| `android-app/.../MainActivity.kt` | 中继相关设置项隐藏、校验收敛 |
| `android-app/.../res/layout/activity_main.xml` | 「连接方式」补 id |
| `android-app/.../service/SessionService.kt` | 观看者判断、加密失败处理 |
| `android-app/.../service/RcAccessibilityService.kt` | 续笔间隔、队列上限、降级重发 |
| `android-app/.../capture/ScreenEncoder.kt` | 启动/崩溃退避重建、暂停排空、码率重下发 |
| `android-app/.../server/HostServer.kt` | 异常断开补 `onClientGone` |
| `master-web/index.html` | 交互与内存相关共 12 组改动 |
| `master-web/crypto-fallback.js` | PBKDF2 异步版（让出主线程） |
| `relay-server/public/*` | 与 `master-web/` 同步（MD5 一致） |

### 一、中继功能隔离（默认关闭，代码全部保留）

按需求把中继从主路径上摘下来，但不删代码。

- **`Pref.RELAY_FEATURE = false`**：新增 `relayEnabled`；`mode` 的 getter 在开关关闭时恒返回 `direct`，老版本存过 `relay` 的机器升级后也会被强制拉回直连，不会出现「设置里选过中继、新版本没界面却连不上」的僵局。
- **设置页隐藏三项**：`lbMode`（连接方式标题）、`rgMode`（直连/中继单选）、`etRelay`（中继地址）在开关关闭时统一 `View.GONE`，整块模式绑定逻辑包进 `if (relayOn)`，不注册无效监听。原「连接方式」TextView 没有 id，无法在代码里隐藏，已补 `android:id="@+id/lbMode"`。
- **会话分支收敛**：`SessionService` 三处判断（启动走中继、`hasViewer()`、断线宽限清理）都加上 `Pref.relayEnabled &&`；`updateEncoderPause()` 改为复用 `hasViewer()`，避免两处逻辑各自演化。
- **网页端 `RELAY_ENABLED = false`**：URL 里的 `#room=` / `?room=` 一律忽略，`room` 恒为空，`isRelay` 恒假 → `canHttp()` 恒真，上传自然全部走 HTTP 通道。中继分支（wss `/client`、`canHttp` 判断、`relay-server/`）原样保留。
- **恢复方式**：同时把 `Pref.RELAY_FEATURE` 与网页 `RELAY_ENABLED` 改回 `true` 即可，两处注释互相指向。当前版本 README 的「方式 B：自建中继」已标注需自行开启。

### 二、连接与画面

1. **断线重连花屏 / 卡死**：`connect()` 里在断开旧 ws 之前先 `closeStream()`。旧的下行流不关、新流又开，两路 H.264 交织进同一个 jmuxer 就会花屏。`openStream()` 增加 `streamGen` 代次校验，循环顶、循环底与 `finally` 三处都 `reader.cancel()`，旧流读到一半立刻退出。
2. **黑边误触**：画面按 `contain` 显示，四周黑边不属于手机屏幕。`norm(e)` 原来把坐标夹到 `0..1` 就发出去，夹紧后正好落在状态栏 / 导航栏手势区，表现为「点黑边结果手机返回了」。现在返回 `{x, y, inside}`，`inside` 为假时 `pointerdown` 直接丢弃，不抢事件、不进拖拽态。边缘留 4px 容差，避免手指压线漏点。
3. **首连卡顿数秒**：http 直连没有 WebCrypto，密钥要走纯 JS 的 20 万轮 PBKDF2，主线程会冻住 1~4 秒，看起来像「连上了又卡死」。新增 `PureCrypto.pbkdf2Sha256Async()`，每 8000 轮 `setTimeout(step, 0)` 让出主线程；握手期间 loading 显示「正在协商加密… 37%」。同步版与异步版输出逐字节一致（已校验）。
4. **主控端屏幕常亮**：新增 Screen Wake Lock。会话期间申请 `screen` 锁，`hello` 成功后申请，`closeSocket` / `bye` / 结束会话时释放，页面切回前台自动重申请。不支持的浏览器静默跳过。
5. **编码器不再一崩就黑屏到底**：`ScreenEncoder.loop()` 重构。
   - 启动失败按 1s / 2s / 4s 退避重试 3 次，仍失败才上报放弃。原来线程直接 `return`，主控那边就是永久黑屏，只能结束会话重来。
   - `dequeueOutputBuffer` 抛异常（部分机型旋转 / 切分辨率时会抛）不再 `break` 出整个线程，记 `codecError` 后走重建，300 / 600 / 1200ms 退避。
   - 失败计数只在编码器稳定跑过 3 秒后才清零，否则「一崩一重建」会把计数反复归零，永远退不出去。
   - 暂停期间调 `drainWhilePaused()` 把残留帧取走丢掉。原来暂停直接 sleep，恢复后队列里全是暂停前的旧帧，pts 落后一大截，会被 `autoTuneQuality` 误判成编码卡顿而降档。
   - `setPaused(false)` 恢复时清零 lag 统计，暂停时长不再被当成「编码跟不上」的证据。
   - `setTransferMode()` 去掉幂等短路，抽出 `applyBitrate()`：原来传输开始时编码器可能还没起来（`codec == null`），只记下标志没真正下发，之后再也不会重试 → 传输结束后码率永远停在低档。`startEncoderWith()` 末尾补一次 `applyBitrate()`。
6. **异常断开残留会话**：`HostServer.onException` 补 `svc.onClientGone()`。手机切网、Wi-Fi 掉线、主控端强杀都不会走 `onClose`，漏掉这一步会让会话一直以为还有人在看，编码器永远不停、状态灯也亮着。

### 三、触控与键鼠

1. **续笔间隔 16ms → 10ms**：无障碍 `dispatchGesture` 只接受「有时长的笔画」，且必须等上一段 `onCompleted` 才能续写，所以段时长直接等于采样周期。16ms（≈60Hz）长按拖动时手指已经走了、画面还停在上一段，手感是「拖不动」。压到 10ms 明显跟手；低端机被系统拒绝派发时自动回退 16ms 并立刻重发当前段（不是丢掉队列让用户重按）。
2. **每根手指独立节流**：原来 `lastMoveSent` 是全局时间戳，双指缩放 / 双指拖拽时两根手指互相抢 8ms 配额，其中一根的轨迹被抽稀成折线。改为 `lastMoveAt: Map<pointerId, ts>`，`up()` 时清理。间隔按设备区分：鼠标 8ms，触摸 12ms（触摸屏本身约 60Hz 采样，压到 8ms 只是把同样坐标多发一遍，还会在被控端队列里堆积）。
3. **触控队列上限 24**：链路抖动时旧 move 已经没有意义，无上限会让「手指抬起」排在一堆过期坐标后面，表现为松手后画面还在滑。超限时优先丢最旧的 `move`，保留 `down` / `up`。
4. **失焦补发 up**：浏览器在窗口被切走时不会补 pointerup（Alt+Tab、锁屏、切标签页）。被控端会一直停在「手指按着」的状态，画面卡在拖拽中途、点什么都不响应。新增 `releaseAllPointers()`，挂到 `blur` / `pagehide` / `visibilitychange`，按最后已知坐标补发 up。
5. **桌面端键鼠约定**（对齐 scrcpy / ws-scrcpy）：右键 = 返回，中键 = 桌面；`Esc` / `Alt+←` 返回，`Alt+→` 最近任务，`Alt+↑` 主页，`Alt+↓` 锁屏，`PageUp` / `PageDown` 音量 ±。`Esc` 优先关本页面板（文件 / 任务），再当返回键。这些键原来会被「任意字符键 → 聚焦隐藏输入框」那条规则吞掉，第一次按只生效聚焦。
6. **第一个字符不再丢**：聚焦隐藏输入框后立刻把触发聚焦的那个字符补发出去。原来只调 `focusKb()`，用户打的第一个字永远被浏览器吃掉。
7. **输满 6 位自动连接**：只在「未连接、且这次输入是真的新增一位」时触发，删除操作与握手进行中都不触发，避免反复发起握手互相顶掉。桌面端入口自动聚焦 PIN 框。

### 四、文件传输与内存

1. **上传不再 OOM**：`uploadHttpSingle` / `uploadHttpParts` 与 WS 分片路径都改成滚动窗口——每攒 4~8 帧（1~2MB）合成一个 `Blob` 放进结果数组并清空临时数组。原来把全部分片留在 `parts` 里最后 `new Blob(parts)`，大文件会在 JS 堆里同时存在「原始切片 + 密文数组 + Blob 副本」三份。加密模式每 16 块 `await setTimeout(0)` 让出主线程，避免长任务卡住画面。
2. **下载边收边落盘**：收到的分片先进 `dlAcc`，攒够 1MB 合成 `Blob` 存进 `dlParts` 并清空窗口（`DL_FLUSH = 1MB`）。`Blob` 由浏览器管理、大文件会落到磁盘，JS 堆里只留一个 1MB 窗口。原来直接 `push(u8.subarray(1))` 保留全量 `Uint8Array`，1GB 文件就是 1GB 堆内存。`file-meta` / `file-end` 同步重置缓冲，完成判断从 `dlParts.length` 改为 `dlActive`（空文件也能正确收尾）。
3. **全页拖放**：文件拖到页面任意位置即可发送，不必先点开「文件」面板再对准虚线框。未连接时提示「请先连接被控端」，`dragover` 无条件 `preventDefault`（否则浏览器会直接在新标签页打开文件）。拖到 `#drop` 上仍走原有高亮逻辑，全页监听跳过以免重复上传。
4. **全页 Ctrl+V**：焦点不在输入框时，剪贴板文本直接同步到手机剪贴板。

### 五、安全与健壮性

1. **随机源换 SecureRandom**：`Pref.pin` / `regenPin` 原来用 `java.util.Random()`，`randomHex` 用 `Math.random() * 16`。二者都由时间种子推导，同一毫秒首次启动的两台机器可能生成同一个 PIN，且可被反推——PIN 是唯一凭据。统一改为 `SecureRandom`。
2. **连接页 XSS**：`overlay()` 原来 `innerHTML` 写入，被控端下发的会话结束原因（`m.reason`）会被当 HTML 解析。改为 `setOverlayText()`：按 `<br>` 切段后逐段 `createTextNode`，保留换行效果、不解析任何标签。
3. **加密失败不再退回明文**：`SessionService.wrapText()` 原来 `catch` 后直接返回原文，明文一发出，主控会把剪贴板内容 / 文件回执 / 输入框文本当正常消息接收，端到端加密静默失效而用户看不出来。现在改发 `{"t":"enc-fail"}` 标记（主控忽略未知类型）并记日志。

### 六、验证

已通过：

```text
node tools/check-html-js.js master-web/index.html          → 1 段内联脚本，失败 0 段
node tools/check-html-js.js relay-server/public/index.html → 1 段内联脚本，失败 0 段
node --check master-web/crypto-fallback.js                 → 通过
node tools/check-pbkdf2-async.js                           → 同步/异步哈希一致，PASS（1318ms）
node tools/check-braces.js <6 个 .kt>                      → 全部 OK
```

`master-web/` 与 `relay-server/public/` 两份副本 MD5 一致：

```text
index.html          48EF545A8A4AC44A6C7F83A1AA1496C2
crypto-fallback.js  6D35EF13746AEED0A590356CF31CF31F
```

**未完成**：Kotlin 侧未做编译验证（本机无 Android SDK）。改动涉及 `Pref.kt`、`MainActivity.kt`、`ScreenEncoder.kt`、`HostServer.kt`、`RcAccessibilityService.kt`、`SessionService.kt` 六个文件，需在装好 SDK 的机器上跑一次 `./gradlew :app:assembleDebug` 确认。

### 七、补充修复（`8f5a170`）

1. **断线后残留下载缓冲**：`resetLinkUi()` 只清了画面与输入框状态，没清下载缓冲。会话中途断开时 `dlParts` 里可能压着几 MB 的 `Blob` 一直留到下次下载；更实际的问题是 `dlActive` 残留为 `true`，新会话收到的 `file-end` 会被误判成「当前下载完成」（判断条件是 `m.ok && dlId===m.id && dlActive`），走错分支直接触发一次假保存。现在 `dlParts` / `dlAcc` / `dlAccBytes` / `dlId` / `dlActive` 一并重置，同时 `paintGen++` 让上一条上屏检测链失效。
2. **触控 e2e 生成代码缺常量**：`e2e/test-touch-chain.js` 从源码切片拼装可编译的 Kotlin 类，切片起点是 `private val strokes`，但 `companion object`（含 `MAX_TOUCH_QUEUE`、`touchIntervalMs`）在它之前，不在切片内，而 `touch()` 段直接引用这两个常量 → 生成的代码必然编译失败。改为从源码正则取值后拼一段 `companion object` 插入，常量只维护一份，不会和被测源码漂移。

### 八、兼容与注意

- 老版本存过 `mode = relay` 的机器，升级后自动回直连，无需手动清数据。
- 改完 `master-web/` 必须同步复制到 `relay-server/public/`（两份是独立文件，不是软链），否则中继部署的仍是旧页面。
- 触控手感相关常量集中在 `RcAccessibilityService.touchIntervalMs`（默认 10）与网页 `pointermove` 的 8 / 12ms 阈值，低端机可单独回调。
