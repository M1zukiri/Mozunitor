# Android 迁移状态

更新时间：2026-11-29 16:05 +08:00

- 契约：D1–D6 已批准（`decisions.tsv` 第一行）。
- 主仓库：`***REMOVED***\Desktop\兴趣\Mozunitor`，分支 `feat/1.2-mesh`，顶提交 `c036f83`
  （代码 `c4a20ad` + pr-109/110/111 + release 构建配置 + pr-112/113 + pr-114 墓碑 + pr-115 切根语义）。
- 状态：**8 个单元 PR 与 8 个补丁单元全部合并**（101/105/102/106/103/104/106b/107/108/109/110/111/112/113/114/115），
  合并后 Python 两条 selftest 与 Android 构建均 exit 0；release 包（R8 + arm64-v8a，1.8 MB，含 SAF）
  已装上真机（Redmi 23054RA19C / Android 15）完成两轮功能验收：面板、登录、总览、服务入口、WebView、
  停止/重启/历史、配对、设备通道、吊销后令牌失效卡片、SAF 接收目录双向同步，全部通过。
  pr-114（桌面端 1.3.15 删除记忆同步到安卓端）已合并，端到端证据来自模拟器与 selftest，真机一轮已补跑（见下节）。
  pr-115（切根询问 + 桌面重传 + 配对键盘）已合并，模拟器验了两个提交分支，真机 fresh 两轮待补（见缺口）。

## 已合并

| PR | 合并提交 | 内容 | 验收 |
| --- | --- | --- | --- |
| pr-101 | `90f90c8` | Compose 基础壳、面板 URL、每面板 `OkHttpClient`+`CookieJar`、CSRF、401/403/409、TOFU pin、DataStore+Keystore | 47 tests；冷启动 3.3–3.8 s |
| pr-105 | `7f661e3` + `b94d9b5` | `POST /api/device/channel` 长轮询、`DeviceChannelHub`、路径级 2 MiB 上限、`network` listener 路由 | 三 selftest exit 0；往返中位 2.5 ms |
| pr-102 | `155ff80` | 登录后总览页、列表页「打开总览」、401 过期提示 | 69 tests；返回后可再进总览 |
| pr-106 | `aeaecd0` | `_SyncPaused` 暂停语义、`status()` 归一、设备 peer 接线、timeout 600 s | 46 + 93 PASS；D4 100 MiB 26.9 s |
| pr-103 | `29c2faa` | 服务入口页、WebView 指纹校验、HTTP 默认拦截+开关、Basic Auth、退出清 Cookie | 122 tests；`ssl-ok` / `ssl-cancel` 实测 |
| pr-107 | `abde55e` | 设备桥：配对、通道客户端、`DeviceBridge`、令牌存储、本地 op 执行器 | 103 tests；live 由 108 的 Gate 补验（配对 3 次、长轮询 25 214 ms、吊销后阻断、桌面 run 经通道执行） |
| pr-104 | `defeef6` | 服务操作页、`/api/stop`/`restart`、409 锁、历史、`/api/op` 动态表单 | 164 tests；停止 6.6–10.3 s、重启 0.7–1.2 s |
| pr-106b | `3a0f611` | 设备作用域 API（`/api/device/sync`、`/conflicts`）、拒绝审计、2 s 冲突限流、暂停任务 `run` 短路 | 四 selftest 全 exit 0；Gate 44 项全过 |
| pr-108 | `c4a20ad` | 手机端同步 UI：任务列表、暂停/继续/立即同步、冲突页、401 清令牌跳配对、client 缓存、generation 丢弃迟到响应 | 260 tests；Gate live 全过（暂停 1.397 s、401 令牌 4→3） |
| pr-109 | `3e6dc64` | `DeviceTokenStore` 版本流 + 配对页订阅重读、失效通道自动停 | 264 tests；真机吊销后配对页实时消失 |
| pr-110 | `19dedad` | 桌面「配对设备」区块：生成配对码、倒计时、设备清单、吊销 | `node --check` 0；`ui_fileshare_check` 73 PASS；Playwright 44/44 |
| pr-111 | `95587e6` | 通道 401/403 时删本地令牌；`DeviceBridge.rejected` 事件驱动配对页失效卡片（进程内），`clearRejected` 精确清除 | 274 tests；Diff 两轮（首轮 1 High + 2 Medium 已修）；真机 live 待装 release 包 |
| pr-112 | `0485573` | 设备桥悬浮按钮按路由避让：`EntryVisibility.allows`（`panels`/`settings`/`sync`/`overview/*`）+ `PairEntryHost(showEntry)` | 278 tests；Gate 逐页计数 panels=1/login=0/overview=1/links=0/WebView=0/ops=0；WebView 底部按钮可点 |
| pr-113 | `37fbb01` + `40cf073` | SAF 可选接收目录：`ShareBackend`/`FileShareBackend`/`SafShareBackend`/`ShareRootStore`，设置页「接收目录」，切根 restart 桥 | 297 tests；真机 read 7 文件 3,145,931 B 与 write 14 B 哈希一致；32 MiB pull 42.76 s（私有根 54.62 s） |
| pr-114 | `3a6e76a` | 删除记忆（桌面端 1.3.15 对齐）：`TombstoneStore`（分页/快照/误判保护/reset）、`tombstones` op、`delete` 记墓碑、`remote_path` 拼键查墓碑 | 323 tests；`fileshare_sync_selftest` 99 PASS、`device_sync_selftest` 50 PASS；模拟器端到端见下节 |
| pr-115 | `c036f83` | 切根语义方案 C：`manifest_sig` 响应加 `root`/`root_mode`，桌面按 `carry` 重传、`fresh` 打 `stale`；`ShareRootStore` 两阶段 `prepare/commit/cancel`；设置页三选对话框；配对页 `imePadding` + `ImeAction.Done` | 328 tests；`fileshare_sync_selftest` 112 PASS、`device_sync_selftest` 50 PASS；模拟器验两个 commit 分支 |

## pr-115 切根语义与配对键盘（2026-11-29 15:00–16:05）

- 语义（用户选方案 C，搬运由**桌面重传**执行）：设备端 `manifest_sig` 响应加 `root`（内部存储固定 `"internal"`，
  SAF 用 `treeUri` 的 SHA-256 前 16 位）与 `root_mode`（`carry|fresh`）；桌面 `remote_root` 记 store，
  `carry` 把本轮 `delete_local` 改写为 `push`，`fresh` 改写为任务级持久化的 `stale`（`_plan`/`_plan_pull` 双跳过，
  远端出现同名即解冻，新一轮 `carry` 清空）。`root` 缺失时**完全不介入**，保证 WebDAV / 桌面↔桌面行为与今天逐字节一致。
- 为什么不是 `forget`：`forget` 会在下一轮让 `prev is None` + 新根无墓碑 → 重新 `push`，等于延迟一轮的搬运；
  brief 已记这条偏离（`docs/android/briefs/pr-115.md`「实现偏离（已批准）」）。
- 设备端：`ShareRootStore` 两阶段（`prepare` 校验暂存 → `commit(uri, mode)` 才落盘，`cancel` 释权），
  设置页切根后弹三选对话框（同步过去 / 只使用新目录 / 取消），未 commit 前保持旧根。
- 配对键盘：`PairScreen` 加 `imePadding()` + `consumeWindowInsets(innerPadding)`，配对码框 `ImeAction.Done` 可直接提交。
- 验收：`fileshare_sync_selftest` **112 PASS / 0 FAIL**、`device_sync_selftest` 全通过（`tools/device_sync_selftest.py` 未改，
  `git diff 9be9ba7..HEAD --stat -- tools/device_sync_selftest.py` 为空）；Gate 独立跑 43/43 tasks、39 suites / 328 tests、
  APK 13,559,025 B `C746A91C…E46BD0`、`RootMode`/`PreparedShareRoot`/`IdentifiedShareBackend`/`ShareRootStore` 均 `C d`；
  IME 上边界 y=1580、滚动后配对按钮 `[503,1157][577,1210]` 完全在其上方。
- 模拟器补验（root 在合并前做，Gate 未覆盖）：`只使用新目录` → 「当前：pr115gate」、对话框关闭；
  `同步过去` → DataStore 落盘 `tree_uri=content://com.android.externalstorage.documents/tree/primary%3ADownload%2Fpr115gate`、
  `root_id=2ca356e7d85d6df6`、`root_mode=carry`。
- 合并后：`fileshare_sync_selftest` 112 PASS、`device_sync_selftest` 全通过、`Y:\android` `--rerun-tasks` BUILD SUCCESSFUL 2m、
  APK 13,559,025 B `DA5F5D5A…D2691`（与 worktree 产物一致）。

## pr-114 删除记忆（2026-11-29 03:00–03:20，模拟器 + selftest）

- 契约：手机端 `tombstones` op 返回**共享根相对**路径；清单消失记墓碑时带 `directory` 前缀，与 `delete` 记录同一域；
  误判保护「消失条数 > max(20, 上轮总数/2)」命中时墓碑与快照都**不动**（宁可漏记，不让桌面删本地文件）。
- 桌面侧同轮修了一处键错位：`mozunitor/fileshare/sync.py:935` 原来 `tombstones.get(rel)`，与手机端的共享根相对键对不上，
  所有 `remote_path` 非空的任务墓碑永不命中——本机历史任务恰好全是子目录，等于功能没生效。现改为
  `tombstones.get(_join(remote_path, rel))`。**桌面端 1.3.15 自身也有这个错位（对桌面↔桌面/WebDAV 子目录任务同样失效），本次一并对齐。**
- 合并后复跑：`fileshare_sync_selftest` 99 PASS / 0 FAIL、`device_sync_selftest` 全通过，均 exit 0；
  `Y:\android` `--rerun-tasks` BUILD SUCCESSFUL 2m20s、APK 13,542,641 B `45ABB6A7…AC287F`（与 worktree 产物逐字节一致）。
- 模拟器（`mozu36b`，Android 16）端到端：`remote_path=gate114` 双向任务推 3 文件 → 设备 `rm beta.bin` →
  墓碑落盘 `gate114/beta.bin` → 再 run `deletes:1`、本地消失、`bytes_out` 不变（**没推回**）；设备新增 `new.txt` 能拉回；
  `force-stop` 重启后 `tombstones.json` 逐字节不变、行为不变（落盘而非内存）；切根到 SAF 后旧根墓碑不生效（旧删路径被重新推上去，符合预期）。
- 真机一轮已于 2026-11-29 14:29–14:33 补跑（`<phone>:<port>`，同机型，debug 包 `45ABB6A7…AC287F`）：
  首轮 push 3 文件 `bytes_out=1048610` → `run-as` 删 `beta.txt` → 30 s 清单缓存窗口内的 run 是 no-op（`stats` 不变，符合已知 gap）
  → 缓存过期后 run `deletes:1`、本地 `beta.txt` 消失、`bytes_out` **不变**（没推回）；
  手机新增 `delta.txt`（6 B，`cp` 落盘）→ run `bytes_in:6`、本地出现；
  `temp/d3/state/fileshare/archive/ec219d/2026-11-29/` 存有 4 个被删文件的副本（alpha/beta/delta/gamma，共 1,048,616 B）。
- **真机复现切根删除（C 方案要修的问题）**：切到 SAF `mozu-share` 后，若新根下**存在** `remote_path` 同名目录（哪怕是空的），
  run 即 `deletes:4`、本地 `smoke114` 被清空、`bytes_out` 不变；若该目录**不存在**，则整轮报
  `远端同步目录不存在，本轮跳过`（`state=error`）且不删 —— 这层保护只在子目录任务上生效。
- **真机 UX 缺陷（mid，pr-107 起）**：设备桥页填完配对码后软键盘遮住「配对」按钮，必须先按返回键收键盘才能点击；
  UI 自动化连续三次把点击打进键盘（设备名被输入成 `AnNH4YUK5B`）。待随 pr-115 一并修。

## 缺口与后续（pr-114 新增）

- **切根后桌面 base 不重置会静默删本地文件（High，非 pr-114 引入，被切根验收暴露）**：切到新根跑一轮时远端没有
  `new.txt` 而 base 仍记着它 → `sync.py:946-948` 走 `prev` + `_meta_same` → `delete_local`，本地 4→3 文件。
  设备端切根只清自己的墓碑/快照，桌面收不到对应信号。
  **用户已定方案 C（2026-11-29）：切根时询问「把现有文件同步到新目录？」**，不采用「自动只建基线」——
  后者挡掉删除后第二轮会把本地独有文件 push 到新根，等于把「静默删除」换成「静默搬运」，语义仍模糊。
  C 需要：`manifest` 响应带共享根标识（现无；`epoch` 是进程内 `private var`，重启归零，需改成持久指纹）；
  切根时由移动端弹出选择；桌面按用户选择决定该轮是「搬运」还是「只对齐新根、不动本地独有文件」。另开单元。
- 删除后 30 s 内 `run` 是静默 no-op：`LocalOpExecutor.kt:344-362` 的清单缓存 TTL 30 s，`stats` 与上轮相同、无 error 无
  `waiting_reason`，验收时容易误判「墓碑没生效」。可考虑 `run_now` 时失效缓存或缩短 TTL。
- `limit=0` 实现里当缺省（2000），而契约写 1..5000 越界 `E_LIMIT`；单测按实现断言 → 契约与实现需择一并改一侧。
- 墓碑 op 的 `cursor` 已钳到 `Int.MAX_VALUE`；`TombstoneStore.page()` 整读整解无缓存（20 万条约 365 ms，`record` 约 706 ms）。
- 首轮只写快照、不追认历史删除；SAF provider 报 `size=0` 时墓碑大小不符会退回「推送+冲突」；单页只按条数不按字节预算。

## release 包（2026-11-28）

- 签名：新建 keystore `~/.android/mozunitor-release.keystore`（alias `mozunitor`，RSA 4096，10950 天），
  证书 SHA-256 `36d02c34b2a0ae6d89e8df9afe41e243e122e42cb1581c7680112ed103aa7fbe`；
  凭据 `~/.android/mozunitor-release.properties`，仓库内 `android/keystore.properties`（gitignore）。
- 构建：`Y:\android\gradlew.bat :app:assembleRelease -PabiSplit=true`（不开 `-PabiSplit` 时出 universal 包）。
  R8 + 资源压缩全开；`proguard-rules.pro` 保留 kotlinx.serialization，Tink/OkHttp 可选依赖 dontwarn。
- 产物：`app-arm64-v8a-release.apk`，含 pr-113 时 1,864,487 B、SHA256
  `623806487F38A4DC9FFF117D58676BCC0A0EF0E02D87973748E16C869F2281D8`（pr-112 时为 1,847,918 B）；
  debug 包 13.5 MB → release 1.8 MB。
- **构建必须 `--rerun-tasks`**：Gradle 增量在 `subst` 盘上曾产出缺类 dex（APK 内 `ShareRootStore` 只有引用、
  无定义，启动即 `NoClassDefFoundError`）。发版前用 `apkanalyzer dex packages <apk>` 抽查新类是否 `C d`。
- 真机安装：debug → release 切换必须先 `adb uninstall`（签名不同，`INSTALL_FAILED_UPDATE_INCOMPATIBLE`）。
  MIUI 下 `adb install`（含 `-i com.miui.packageinstaller`）会报 `INSTALL_FAILED_USER_RESTRICTED`；
  **有效路径**是 `adb push <apk> /data/local/tmp/x.apk` 后
  `adb shell pm install -r -i com.miui.packageinstaller /data/local/tmp/x.apk`
  （`/sdcard/Download` 路径 `pm install` 打不开，FUSE 权限）。装后 `versionName 0.1.0`、
  `primaryCpuAbi=arm64-v8a`，冷启动 `am start -W` 322 ms（pr-113 包）/ 424 ms（pr-112 包）。

## 真机验收（2026-11-28，Redmi 23054RA19C / Android 15 / API 35 / arm64-v8a）

- `powershell.exe -File tools\android_selftest.ps1` 构建 + 单测 PASS；`adb install` 后冷启动 `am start -W` 1274 ms。
- 加面板（`https://127.0.0.1:18543`，`adb reverse`）、指纹核对一致、登录、总览 6 服务、服务入口、
  应用内 WebView（`ssl-ok`，D3 登录页正常渲染）、停止 6.1 s、重启 0.4 s、历史 16 条，全部通过。
- 配对：桌面 `POST /api/pair/start` 出码 → 手机输入 8 位码配对成功、通道「运行中 / 轮询」。
- 设备通道实测：桌面建任务（peer 为新配对设备、share `a10001`）→ 3 文件 1,048,638 B 写入手机
  `files/bridge`（`run-as ls` 确认 `a1mb.bin`、`note.txt`、`sub/inner.txt`）。
- 吊销：桌面 `POST /api/devices/revoke` 后手机通道转「已停止」，配对页在令牌被移除时实时刷新（pr-109）。
- **release 包复验（同上机型，装 `app-arm64-v8a-release.apk`）**：冷启动 424 ms；加面板 → 指纹核对一致 →
  登录 `<admin>` → 总览 `0/6 在线 · 6 异常`（demo 探针端口无人监听）→ 服务入口（demo1 应用内、
  demo-web「已拦截」）→ 应用内 WebView 渲染 D3 登录页 → HTTP 拦截 Snackbar（前台仍是本应用）→
  开开关后 Via 打开 → 操作页重启 0.6 s、停止 6.1 s、历史两条。配对码 `YC4EGJUN` 配对成功；
  桌面建任务后同步 `files=3 / bytes_out=1048610`，手机通道「轮询 26 次 · 已执行 25 个任务」。
- **pr-111 实测**：桌面吊销该设备 → 手机下一次轮询后通道「已阻断 / 需要登录」，配对卡片变
  `令牌失效（红）· 本地令牌已移除 · 设备令牌已失效，请重新配对`，只剩「忘记」按钮。
- **桌面配对 UI（pr-110）实测**：`http://127.0.0.1:18100` → 文件共享 → 「配对设备」区块生成
  `T6AJC849`（倒计时 04:58）、显示面板地址与证书指纹、「已配对设备」列出 5 台未吊销设备并带「吊销」。
- **Keystore 限制**：该机 keystore2 报 `SECURE_HW_COMMUNICATION_FAILED` /
  `MiteeKeymint_ipc: Keystore trusted application is not connected`，`CredentialStore` 与
  `DeviceTokenStore` 都降级为内存存储 → 面板口令与设备令牌重启后需重输 / 重配。根因在设备系统，
  app 的降级提示与内存回落行为正确（`W DeviceTokenStore: Keystore 不可用，设备令牌仅保留在内存`）。

## pr-113 release 复验（2026-11-29 00:44–00:55，同机型）

- 包：`623806487F38…`（含 pr-112 + pr-113），`pm install -r -i com.miui.packageinstaller /data/local/tmp/rel.apk` 装成功。
- 冷启动 `am start -W` **322 ms**；加面板 `D3` / `https://127.0.0.1:18543` / `<admin>`，指纹 `85:AD:B9:…:5C` 一致，登录进总览。
- 配对：`POST /api/pair/start` 出码 `6G53Z6DR` → 手机输入 → 卡片「运行中 / 令牌 mozd… · 11-29 00:49」。
- 设置页「接收目录」：`选择目录` → DocumentsUI 停在 `Download/mozu-share` → 「使用此文件夹」→ 系统「允许」→
  「当前：mozu-share」；release 包下 SAF 选择、持久化授权均正常。
- read：任务 `c6bee9`（pull，`remote_path:smoke`）→ `stats={files:7, bytes_in:3145931}`、`state:idle`、`last_ok` 有值；
  7 个文件 SHA256 与手机侧 `sha256sum` 逐一一致（含 2 MiB `smoke-big.bin`、1 MiB `g2big.bin`、刚造的 18 B `root-check.txt`）。
- write：任务 `06f36c`（both）推 14 B `rel-write.txt` → 手机 `mozu-share/rel/rel-write.txt` 哈希
  `6dfdfe2a…9696d6` 与桌面一致。
- debug 包同版复验（01:32 前后，`app-debug.apk` `DF1B485D…` 重建后）：read 7 文件 3,145,931 B、write 16 B
  `merge-check.txt` 哈希一致，证明修复提交（AutoClose 流、判定表）在真机 SAF 路径上成立。

## 合并后验证（`c4a20ad`）

- Python：`security_selftest`、`security_http_selftest`、`device_channel_selftest`、
  `device_sync_api_selftest`、`device_sync_selftest`、`fileshare_sync_selftest` 全部 exit 0。
- Android：`Y:\android\gradlew.bat :app:testDebugUnitTest :app:assembleDebug` BUILD SUCCESSFUL（260 tests）。

## 缺口与后续

- 冷启动：真机 release `am start -W` 322 ms（pr-113 包）/ 424 ms、debug 1274 ms（均达标）；模拟器 3.3–5.2 s 是 debug + SwiftShader 开销。
- 100 MiB 的 app 内进度未验（D3 无 WebDAV 共享）；引擎侧 D4 已实测 26.9 s。
- 真机 read 方向已在 pr-113 补验（SAF `mozu-share`，7 文件哈希一致）；私有根 read 仍只有单测与 selftest 覆盖。
- `TlsFingerprint.matches()` 大小写敏感；`AuditLog` 不随 `MOZU_STATE_DIR` 走。
- 106b 已知限制（409 非原子、删除竞态 400、同目录重复冲突、冲突名带旧设备名）见 `DEVICE_API.md`。
- 该真机 Keystore 不可用（见上节），令牌持久化在本机不可验证；换机或系统修复后复测。
- pr-113 遗留：SAF `move` 成功路径与临时文件清理无 JVM 单测（需 Robolectric 或注入式 seam）；SAF 覆盖写非原子，
  失败可能留 `.mozu-move-<随机>`；provider 授权被系统撤销后的真实回落只在代码层验过；切根会中断在途 op。
- perf 口径：契约「1 MiB ≤1.5 s」按单次 read op 计（8 MiB 扣启动 ≈1.0–1.1 s/MiB）；任务级端到端含连接、
  清单与落盘，1 MiB 实测 1.89 s、8 MiB 8.76 s（`adb pull` 基线 8 MiB 2.46 s）。
- 设备 id 漂移：该机 Keystore 不可用 → 进程重启后需重配对，每次得到新 `dev_*`，旧任务留在 `waiting`；
  非缺陷，验收时按最新设备 id 建任务。

## worktree 与构建盘

| 目录 | 分支 | 盘符 | 状态 |
| --- | --- | --- | --- |
| `..\Mozunitor-pr101..pr108` | pr/101..pr/108 | — | 已合并并清理（2026-11-27） |
| `..\Mozunitor-pr109`、`..\Mozunitor-pr111` | pr/109、pr/111 | — | 已合并并清理（2026-11-28 23:20） |
| `..\Mozunitor-pr112`、`..\Mozunitor-pr113` | pr/112、pr/113 | — | 已合并（`0485573`、`37fbb01`）并清理（2026-11-29 01:0x） |
| `..\Mozunitor-pr114` | pr/114 | `R:` | 已合并（`3a6e76a`），待清理 |
| 主仓库 | feat/1.2-mesh | `Y:` | — |

`M:`/`O:`/`P:` 是网络驱动器，不能拿来 `subst`；可用盘符从 `R`、`S` 起挑。

## 环境

- JDK 21：`***REMOVED***\.jdks\jdk21.0.13_1`；`ANDROID_HOME=***REMOVED***\AppData\Local\Android\Sdk`；
  emulator 37.3.10、system image `android-36;google_apis;x86_64` rev 7、AVD `mozu36`；WHPX 可用。
- 模拟器 `emulator-5554`（API 36，无窗口）：同一时刻只给一个单元用；装包互相覆盖，不要 `pm clear`。
- 真机 `<phone>:<port>`（无线调试，Redmi 23054RA19C / Android 15 / arm64-v8a / 1080x2460），
  装包走 `adb install -r`，面板地址用 `adb reverse tcp:18543 tcp:18543` 后写 `https://127.0.0.1:18543`。
- 工程路径含中文时 Gradle 8.13 test worker 会 `ClassNotFoundException`，一律 `subst` 到盘符后构建
  （`tools/android_selftest.ps1` 自动选空闲盘符）。
- JDK 25 作 `JAVA_HOME` 会让 Gradle 8.13 的 Kotlin DSL 抛 `IllegalArgumentException: 25.0.4.1`。
- 本机只有 PowerShell 5.1（无 `pwsh` 7），脚本用 `powershell.exe -NoProfile -ExecutionPolicy Bypass -File`。

## D3 隔离实例

- `MOZU_CONFIG=temp\d3\services.json`、`MOZU_STATE_DIR=temp\d3\state`、`MOZU_NET_CATEGORY=Private`，
  经 `temp\d3\run.cmd` + `Invoke-CimMethod Win32_Process Create` 脱离作业启动。
- HTTP 18100 / HTTPS 18543，node `D3-Live`，admin `<admin>` / `<test-pass>`，
  指纹 `85:AD:B9:…:5C`；静态网页 18096（`temp/d3/web`）。
- 模拟器内面板地址写 `https://127.0.0.1:18543`（先 `adb reverse tcp:18543 tcp:18543`），
  `10.0.2.2` 不在 `allowed_hosts`。
- 已覆盖：指纹核对、登录、总览、服务入口、停止/重启/历史、`set-label` 动态表单、配对、同步任务
  暂停/继续/立即同步、冲突卡、401 清令牌。
- 已知坑：实例必须比最近一次 Python 合并更新，否则 `/api/device/sync` 会回 404（旧代码）；
  验 pr-114 时主线实例自报 1.3.13、无墓碑逻辑，必须用 `temp\d3\run-114.cmd`
  （代码源 `Mozunitor-pr114`，config/state 仍指主仓库 `temp\d3`）重启，`/api/setup/status` 应报 `Mozunitor/1.3.15`。
- 写 cmd 脚本不要把含中文的绝对路径硬编码进文件（UTF-8 写盘被 cmd 按 GBK 解码 → `cd` 失败、进程静默不启动）；
  用 `%~dp0` 推导，脚本存 ASCII。

## 卡点

- 真机端到端（pr-114 删除记忆）待补：`adb connect <phone>:<port>` 在 2026-11-29 03:18 仍
  `10061 actively refused`（mDNS 仍在广告旧端口）。手机重开无线调试后按「pr-114」小节的做法补跑一轮。
- 其余已验收部分无卡点。release 包（含 pr-112/113）已装上真机并完成两轮功能验收（见「真机验收」「pr-113 release 复验」）。
- 遗留提醒：MIUI 装 release 包要用 `adb push` 到 `/data/local/tmp` 再 `pm install -r -i com.miui.packageinstaller`；
  debug → release 切换必须先 `adb uninstall`；发版构建用 `--rerun-tasks` 并用 `apkanalyzer` 抽查类。
