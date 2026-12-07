# Sanwu Morse B — SANWUTorch 莫斯码实时发送测试工具

独立的最小 Android 测试应用，按方案 B（实时逐位发送）实现。
**不要改原 APK**：原 APK 没源码，Blutter 只给反汇编；本工具是按反汇编恢复出的协议重写的独立应用。

- 包名：`com.longli.sanwumorse`（独立包，与原包 `com.kscy.sanwutorch` 不冲突）
- 语言：Kotlin，AndroidX，minSdk 26 / targetSdk 34
- 协议依据：`../REVERSE_REPORT.md` 的“Blutter 反汇编补充（2026-12-08）”一节和 `../MORSE_PLAN.md` §2。
  **不要用已作废的 `BLUTTER_FINDINGS.md` 的通道映射**（它把 SMB 当主通道、把 SIB→CIB 当通用选通道，都是错的）。

## 功能

1. BLE 扫描（按原 App 策略：只留名字含 `SANWU_Torch` / `SANWU Torch` / `KT6368A` 的手电，扫 6 秒，按 RSSI 从强到弱排，扫到第一个自动连接）、连接、订阅通知、读 LF 密码上报、认证、断开自动关断。扫描前检查蓝牙与定位开关；扫描失败在日志里写中文错误原因。列表里仍可点选手电手动连接。
2. 界面流程（用户 2026-12-08 01:35 定，同一 Activity 内两个页面，不建新 Activity——BLE 管理器是 MainActivity 私有的实例，建新 Activity 要把 BLE 改成单例才能跨页不断连接，改动大；切页面改动最小且能跑通，AndroidManifest 不用新增注册）：
   - 主页：连接 / 手动验证（功率拉条 + SIB 开关），下方“模式编辑”区点“摩斯码实时播放”进播放页。
   - 认证不在本 App 做：先在原 App 里过认证（设备解锁后接受命令），再用本 App。认证界面已去掉（用户 2026-12-08 03:34 定）。
   - 播放页：输入框输莫斯数字码（只接受 0/1，其他字符拒绝并提示）；“设置参数”按钮点开设置页；“设置参数”旁边是“下发到设备”按钮，点后按已保存的参数把莫斯码下发到设备播放；另有“停止并关断”和发送进度显示。
   - 设置参数页（弹窗）：间隔时间（ms，缺省 200）、开始功率百分比值（缺省 100）、结束功率百分比值（缺省 100）、选择光源（激光 SDB / LED 普通 SCB / LED 多灯 SMB，缺省 LED 普通）、发送方式（功率命令 / 开关命令）、rugby 机型勾选；点“保存”后用 SharedPreferences 持久化，下次打开沿用。
   - 保存模式：播放页“保存当前模式”把当前输入的莫斯码 + 当前全部参数存下来，保存时弹框让用户起模式名（预填自动名“码 · 光源 · 间隔”，可改）；“已保存的模式”列表点一下就按这条的参数直接下发，长按删除；存在 SharedPreferences，重启 App 还在。
3. 发送逻辑：按位定时发，每位一步，连续相同的位不合并；用协程 `delay` 定时，不忙等；停止按钮立即停并关断；App 切后台（`onPause`）时停止发送并关断，不后台常驻；返回键在播放页时先回主页。

## 开始 / 结束功率在实时播放里的含义

与模式段的 S/E 同款，但这里是实时逐位：亮位（1）在位开始时发开始功率对应的 raw，位结束时（下一位开始前）若结束功率与开始功率不同，再发一次结束功率对应的 raw；开始 = 结束（缺省）时每位只发一次。暗位（0）发字面功率 0，不用开始/结束功率。SIB 开关方式下开始/结束功率不适用（1→开命令，0→SIB1）。

## 协议（已验证的事实）

- BLE 服务 FFF0（全称未确认，推断 `0000fff0-0000-1000-8000-00805f9b34fb`），写特征 `0000fff1-0000-1000-8000-00805f9b34fb`，ASCII 文本 + `\r\n`，UTF-8，无响应写，发送队列 30ms 逐条。
- 认证：设备上报 `LF<6位密码>`（通知），原 App 本地比对用户输入的 6 位密码，相等发字面命令 `"SLE)"` 解锁。密码不发给设备，不在日志和界面里明文显示。改密码 `SLF<新>`、保护 `SLD0`/`SLD1` 与本工具无关，不实现。**本工具不做认证**：先在原 App 过认证，再用本 App下发；没设密码的手电不发 LF，本 App 不等它（10 秒提示一次）。
- 实时功率：激光 `"SDB"+raw`，普通 LED `"SCB"+raw`，多灯 LED `"SMB"+raw`；`raw = weak + percent*(1000-weak)/100`，weak 是设备上报的弱功率值（激光 DH、LED CH/MH），未知时按 weak=0 算（100%→1000）；`setPowerValueRaw` 只写本地字段，不发命令，不要用。
- 开关：`SIB1`=全关，`SIB2`=激光开，`SIB3`=LED 开（普通），`SIB6`=LED 开（rugby）。SIB→等回包→CIB 的 select 流程只用于 rugby 界面，普通界面直接发 SIB，不要走 select。
- 0 位优先发功率 0（`SDB0`/`SCB0`/`SMB0`），若实测不灭，UI 里切到“用 SIB 开关发”：1→SIB2/SIB3、0→SIB1。

## 未验证项（实机联调时逐项确认）

| 未验证项 | 怎么验证 |
|---|---|
| `SDB0` / `SCB0` / `SMB0`（字面功率 0）是否合法 | 拉条拖到 100% 再拉到 0%，看灯灭不灭；不灭就切开关命令方式。注意：按原 App 换算公式算 0% 会得到 raw=weak（弱亮），不是灭，所以本工具的 0 位和拉条 0% 发的是字面 0，特意绕开了公式 |
| weak 值（DH / CH / MH） | 连上后看界面“弱功率”一栏的设备上报值；100% 亮度是否等于 raw=1000 |
| C / M 通道各指哪个物理通道 | SCB 不动时试 SMB，看哪路灯亮 |
| FFF1 的 properties（write / notify / read） | 实机属性为准；本工具只用 write + 通知订阅 |
| 服务 UUID 全称 | 先用不过滤扫描确认手电在不在列表里，再谈服务 UUID；若列表里有手电但连接后发现服务失败，说明服务 UUID 推断有误，需用 nRF Connect 核对实际服务 UUID（连接后发现服务时仍按 FFF0 比较） |
| DI / CI / MI 最大值与 DL / CL / ML 锁定语义（0/1） | 看界面“最大值”一栏的上报值，超最大值时是否被钳制 |

## 实机联调步骤

1. 打开 App，点“扫描手电”：按原 App 的策略扫——只留名字含 `SANWU_Torch` / `SANWU Torch` / `KT6368A` 的设备，扫 6 秒，按信号强度从强到弱排；扫到第一个手电就自动连接，不用手动挑（列表里仍可点选手电手动连，自动连失败后的备用入口）。6 秒内没发现手电时看日志：蓝牙没开会写“请先打开蓝牙”，定位服务没开会写“请先打开定位服务（安卓 BLE 扫描需要）”，扫描失败会写中文错误原因（1=扫描已在进行中、2=应用注册失败（重启 App/手机再试）、3=内部错误、4=功能不支持、5=已达扫描上限）。扫描前日志会写“蓝牙：开，定位服务：开”。**权限要求：蓝牙权限 + 定位权限 + 定位服务必须全开**——原 App 也是这样：它扫描前申请 4 次权限并检查定位服务是否开启（`Geolocator.isLocationServiceEnabled`）。如果日志写“附近有 N 个其他蓝牙设备，但没有名字带 SANWU_Torch / KT6368A 的手电”，说明手电没在广播：先确认原 App 能扫到它、且它没连着别的 App。列表里有手电但连接后发现服务失败，说明服务 UUID 推断有误，需用 nRF Connect 核对实际服务 UUID。选设备点“连接”，等界面显示“LF 上报：已收到”。
2. 先在原 App 过认证（设备解锁后才接受命令），再用本 App：点“扫描手电”连上后直接可用，不用输密码。手动验证：先点“LED开”（SIB3）/“激光开”（SIB2）试开关，再拖功率拉条试功率命令（拉到 100% 亮，拉到 0% 灭）。
3. 先手动验证通道：设置参数里光源选“LED 普通 SCB”，拉条拖到 100%→灯应亮；拖到 0%→灯应灭；激光对应光源选“激光 SDB”同样验证。哪路不动就换另一光源试。
4. 点“模式编辑”→“摩斯码实时播放”，输入短码 `101`，点“设置参数”确认间隔 200ms、开始/结束功率 100%、光源正确，点“保存”，再点“下发到设备”，肉眼确认亮灭节奏与位宽。
5. 验证开始 ≠ 结束：设置开始 100%、结束 30% 再下发，看亮位末尾是否变暗（结束功率只在位结束、下一位开始前短暂发出）。
6. 若功率 0 不灭：设置参数里发送方式切到“开关命令”再发一遍。
7. 验证停止与断开：发送中点“停止并关断”，灯应灭；断开连接时应先关断再断开；切后台时发送应停止并关断；重启 App 后设置参数应沿用上次保存的值。
8. 验证保存模式：输一段码、设好参数，点“保存当前模式”，起个名保存；重启 App 后列表里应还在，点一下应直接按这条的参数下发；长按应能删除。

## 功率拉条（主页手动验证，2026-12-08 加）

- 亮/灭两个按钮改成一条拉条：0–100%，步进 0.1%（SeekBar max=1000），旁边显示当前百分比。
- 拖动时实时下发当前设置里选中的通道的功率命令；拖太快时 50ms 最多发一次，停下时补发最终值（30ms 发送队列跟不上全速拖动会积压）。
- 拉到 0% 发字面功率 0（`SDB0`/`SCB0`/`SMB0`），不是按公式算的 weak（弱亮）；其他位置按换算公式发 raw。
- 关断 SIB1 按钮保留。

## 实测结果（2026-12-08，用户实机）

- 摩斯码发送：**SIB + LED 可用**；功率 + LED、功率 + 激光、SIB + 激光暂不可用（原因待查）。
- 认证：原 App 过认证后本 App 可直接用；本 App 已去掉认证界面。
- 待查方向：功率命令是否需先 SIB 开通道再发（先点“LED开”再点“亮 100%”）；激光 SIB2 是否对得上这台手电（用新增的“激光开”按钮单测）；原 App 发功率用的是 `sendStringDirect`（不走 30ms 队列），本工具走队列——单发一次时不应有差别。

## 日志存文件（2026-12-08 加）

- 屏幕日志只留最近 8000 字、关 App 就没；每条日志同时写文件，带时间戳，全量。
- 每次启动一个新文件：`Android/data/com.longli.sanwumorse/files/logs/sanwu-morse-yyyyMMdd-HHmmss.log`（App 专属目录，文件管理器可看），只留最近 5 个。
- 主页日志区下面有“导出日志（分享文件）”按钮，点一下就能把当前日志文件分享出去（微信/QQ/邮件都行）。
- 诊断 LF 收不到时看这三行：`CCCD 写入请求`（false=请求没发出去）、`CCCD 写入完成：status=`（0=订阅真正打开，非 0=通知没打开）、`保护开关上报：LD0/LD1`。
- **LF 密码是什么**：就是手电自己的 6 位数字密码（在原 App 里设的那个），没有通用默认值；设备自己用 `LF<6位数字>` 上报，App 只本地比对、不明文显示。原 App 里从不向设备发密码。

## 构建

- 本地：需要 Android SDK + JDK 17，`./gradlew :app:assembleDebug`。
- GitHub Actions：`.github/workflows/debug.yml`，`workflow_dispatch` 手动触发，产物为 debug APK artifact（不自动发布 Release）。
- **不要创建 GitHub 仓库、不要 push、不要触发构建**——等用户下一步确认。

## 文件清单

- `app/src/main/java/com/longli/sanwumorse/MainActivity.kt` — 单 Activity 界面与流程（主页 + 摩斯码实时播放页，互斥显示）
- `app/src/main/java/com/longli/sanwumorse/ble/Protocol.kt` — 协议常量与命令构造
- `app/src/main/java/com/longli/sanwumorse/ble/TorchBleManager.kt` — 扫描/连接/通知/认证/发送队列
- `app/src/main/java/com/longli/sanwumorse/ble/LogFile.kt` — 日志写文件 + 导出分享（FileProvider）
- `app/src/main/res/xml/file_paths.xml` — FileProvider 分享路径（logs/）
- `app/src/main/java/com/longli/sanwumorse/morse/MorsePreset.kt` — 已保存的模式（MorsePreset + MorsePresetStore，SharedPreferences 存 JSON）
- `app/src/main/java/com/longli/sanwumorse/morse/MorseSender.kt` — 逐位定时发送（开始/结束功率版）
- `app/src/main/java/com/longli/sanwumorse/morse/MorseSettings.kt` — 设置参数（SharedPreferences 持久化）
- `app/src/main/res/layout/activity_main.xml` — 界面布局（layoutMain 主页 + layoutPlayback 播放页）
- `app/src/main/res/layout/dialog_morse_settings.xml` — “设置参数”弹窗布局
- `.github/workflows/debug.yml` — debug 构建工作流
