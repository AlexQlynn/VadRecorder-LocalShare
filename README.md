# VAD 录音机（Android）

一个可 **7×24 小时后台持续录音** 的安卓应用：用 **Silero VAD 神经网络**智能判断有无人声，只把「人声对话段」写入文件（静音，以及风扇、键盘、音乐、纯音等噪声一律丢弃），支持 **M4A / MP3 / WAV** 三种格式，可按**时长、大小或两者同时（先到先切）**自动切割，切割点自动落在**无人声片段**上（不切断一句话），输出文件按**录音起止时刻**命名，按**日期**分文件夹保存；还可选用 IMA OpenAPI 把成品**自动上传到指定知识库的指定文件夹**。

界面为清爽的卡片式设计：支持**深色模式**、图标按钮与自定义滑块，复杂参数收进设置页，主界面突出**大圆形录音按钮**，并实时显示**当前分贝**、**人声概率**、**总计 / 本段两张时长卡片**（每张都含录制时长与实际保存时长）与 **IMA 上传状态**。

> 判定使用端侧 LSTM 神经网络（Silero VAD v4，ONNX Runtime Mobile）输出 P(人声)，**不是音量阈值，也不是浅层 GMM**：模型 629 KB，100% 本地推理，判定过程不联网。录音文件默认只存本机；可选开启**自动上传到 IMA 知识库的指定文件夹**（见第五节），上传时才会联网。

> **公开发布版 v1.0**（包名 `com.vadrecorder.app`，`versionCode 31`）提供完整可构建工程源码；可直接安装的预编译 APK 见本仓库 **Releases** 页面。APK 用 debug 密钥签名，支持 arm64-v8a / armeabi-v7a 真机，Android 8.0+ 可安装；自行构建见第三节。

> **v1.0 相对内部版的主要变化**：包名由 `com.example.vadrecorder` 改为正式包名 `com.vadrecorder.app`；版本号归位为 `1.0`；新增右上角统一菜单（设置 / 帮助 / 赞赏）；新增**帮助页**（功能全介绍 + 按场景设置指南）与**赞赏页**（展示赞赏码）；「永久隐藏多任务卡片」等后台设置从主界面迁入设置页「后台与隐藏」章节；清理了未引用资源与失效文案。此前 v1.16.x 的稳定性修复（静音间隙点「全部文件」不误停录、长时麦克风挂起显式告警 / 自动分段 / 漏录时长显示）均已包含。

> **本次更新**：① 切割不再到点硬切，改为在软上限之后的**无人声片段**处收尾，输出时长接近且小于设定上限；② 切割基准由墙钟改为**实际写入的音频时长**；③ 文件名由 `HHmmss_NNN` 改为 `yyyyMMdd_HHmm-HHmm`；④ 设置页新增「在无人声片段处智能切割」开关与「提前寻找静音点」滑块；⑤ 新增 **IMA 知识库自动上传**：分段收尾后自动传到指定知识库的指定文件夹（支持子文件夹），凭证只存本机、失败自动退避重试；⑥ 切割由 `SplitMode` 三选一改为**时长与大小两个独立开关**，可同时启用、任一先达到上限即切；⑦ 修复 IMA「选择文件夹」把 `media_type=99` 的文件夹条目误过滤、从而提示「根目录没有子文件夹」的问题，并补齐 `retcode` 错误判断；⑧ **自定义保存位置**：默认写在应用专属目录，可在设置页用系统文件夹选择器（SAF）改到任意可读写位置，本地与 IMA 上传都按 `yyyyMMdd/` 每日一层保持层级；⑨ **新增「录音文件」列表界面**：按日期分组、原位播放/暂停/进度条、删除、显示 IMA 同步状态；⑩ **强制中断不再丢数据**：录音被强杀/划掉 App 时残留的 `.part` 临时文件会在下次启动自动修复为**正常可播放文件**（不再留 0 字节损坏副本），且 **IMA 仅同步已切割完成的成品**，正在录制的文件绝不会上传。
>
> **本轮修复（实测反馈）**：⑪ **M4A 改为 ADTS AAC 流式封装** —— 旧版 M4A 用 `MediaMuxer` 分片、依赖 `moov` 在 `stop()` 时写入，强杀后未 `stop()` 的分片没有 `moov`、被错误重命名成「能生成但打不开」的损坏文件；现每帧自带 7 字节帧头（无 `moov` 依赖），截断后仍能逐帧播放，分片由 `M4aMerger` remux 合并成标准 MP4，**彻底解决「划掉 App 后文件无法播放」**。⑫ **修复自定义保存位置复制失败** —— `ExternalStore` 之前把 SAF tree Uri 直接当父文档 Uri 传入 `createDocument`，在部分机型上静默失败、文件只留在默认目录；现改用 `buildDocumentUriUsingTree` 构造根文档 Uri 并补齐失败日志，复制失败时会在 logcat 明确报错。⑬ **「录音文件」界面重构** —— 顶栏文件夹按钮改为**打开录音所在目录**（有自定义位置直接开系统文件管理器，否则给出路径并可复制 / 打开最新录音），刷新按钮重新扫描并提示文件数；列表行**更紧凑**（去掉冗余行）；**长按进入多选**并弹出「重命名 / 分享 / 删除」菜单，可批量分享或删除；IMA「待同步」徽标改为蓝色**「立即同步」按钮**，点击即传该文件，进行中显示「同步中…」、完成显示绿色「已同步」。
>
> **本轮 UI 微调（实测反馈）**：⑭ **多选操作栏按钮文字被裁切** —— 轮廓按钮默认 `insetTop/insetBottom=6dp` 在 `32dp` 高度下会竖向裁切文字，已将四个按钮高度提到 `40dp` 并去掉 inset，`重命名/分享/删除/取消` 完整显示。⑮ **列表再压缩** —— 移除每行的独立删除按钮，卡片内/外边距进一步减小，每行更紧凑；删除统一走长按菜单或多选操作栏。⑯ **长按菜单图标看不清** —— 应用支持 DayNight，深色模式下弹窗菜单背景为深色、而图标原是纯黑 `#FF000000` 几乎不可见，现已将「重命名 / 分享 / 删除」图标**染成与字体相同的颜色**（`text_primary`），深浅模式都清晰。⑰ **「立即同步」为什么有的文件没有** —— 同步控件只对**默认应用目录下的本地文件**显示；通过 SAF 自定义位置保存的副本只持有 `Uri`、不持有 `File`，目前不显示该按钮（其本地源文件仍在默认目录，可在那里操作）。
>
> **本轮优化（实测反馈）**：⑱ **长按菜单改为手指处弹出** —— 不再用系统 `PopupMenu`（会贴在行左侧、背景发黑），改为自定义 `PopupWindow`，**在手指按下的坐标就近弹出**（越界自动收回屏幕内），背景用卡片表面色 `surface`，深色模式下也不再是死黑。⑲ **同步/播放改为并排图标** —— 每行右侧是**同尺寸并排的两个图标**：云朵（同步）与播放；**红色云朵＝未同步**，点击即同步并显示**转圈进度**，**绿色云朵＝已同步**。⑳ **自定义位置不再双份存储** —— 每个分段完成后复制到自定义位置即**删除应用专属目录里的本地副本**，稳定状态下只存一份；同时把 IMA 上传改造为可读取 SAF 副本（先拷到缓存临时文件再上传），因此自定义位置的文件也能「立即同步」，彻底解决「设置了目录却仍占双倍空间」。㉑ **自定义位置(SAF)文件也支持同步** —— 补齐了云朵图标在 SAF 条目上的显示与上传（此前 SAF 项没有同步控件）。

> **本轮优化（实测反馈）**：㉒ **多选不再顶出操作栏** —— 长按选中时列表不再整体下移（原「重命名/分享/删除/取消」一整行按钮已移除），选中数量改为**追加显示在摘要行**（「共 N 个文件 · … · 已选中 K 个」）；批量操作统一走**长按菜单**（分享/删除标题带数量，作用于全部选中项，另加「取消选择」）。㉓ **长按菜单改窄加描边** —— 宽度改为**贴合文字内容**（去掉 168dp 最小宽度限制），并给弹窗背景加 **1dp 描边**，轮廓更清晰。㉔ **桌面快捷方式一键录音** —— 新增可钉到桌面的「一键录音」快捷方式：**点一下直接开始录音（无需打开 App），再点一下立即停止**；入口在**设置页 → 桌面快捷方式 → 添加到桌面**，或**主界面长按大录音按钮**。快捷方式经透明中转 Activity 调用录音前台服务，按当前设置录音；未授权麦克风时自动跳主界面引导授权。

> **本轮 UI 微调（实测反馈）**：㉕ **对号不再挤动文件名** —— 对号改为**常驻占位**（不显示时 `invisible` 而非 `gone`），列表行重排为「对号 | 文件名+元信息 | 云同步 | 播放」，文件名与下方信息**始终左对齐在对号右侧**，选中/取消时布局零位移。㉖ **三图标等大居中** —— 对号、云同步、播放统一为 **32dp 等大**图标，相对整行**垂直居中**（不再只挂在文件名那一行）。㉗ **选中高亮更明显** —— 选中卡片改为**主色 2dp 描边** + 浅色底（原仅换底色太淡）。㉘ **长按菜单加动画** —— 弹窗改为**淡入 + 轻微上浮**出现、**淡出 + 下沉**收起（160ms/110ms），不再突兀弹出。㉙ **绿色云朵可点「从云端删除」** —— 点绿色云朵确认后**从 IMA 知识库删除该文件的云端副本**，本地文件不变；验证云端确实查不到后回到**红色云朵（未同步）**，可重新同步。IMA 删除接口是未文档化隐藏接口（社区实测「返回成功 ≠ 真删除」），因此实现上**多参数格式逐个尝试 + 删除后 search 验证**，只有验证通过才标记未同步；验证不通过会提示「可到 IMA 客户端手动删除」并保持已同步状态。上传时已记录云端 `media_id`（旧条目按标题查找）。

> **v1.8 本轮更新（实测反馈）**：㉚ **两个时长各拆成「总计 / 本段」** —— 「录制总时长」与「实际保存时长」现在各有两行：大数字是**从开始录制算起的总计**（含前面已分割保存的所有分段），下方「本段 xx:xx:xx」只算**当前这一个分片**（从它创建算起，已保存的分段不计入）。例：录 3 小时、人声共 2 小时、已切出 3 个文件、最后一个文件录了 10 分钟且其中 5 分钟有人声 → `录制总时长 03:00:00 / 本段 00:10:00`、`实际保存时长 02:00:00 / 本段 00:05:00`。㉛ **新增快捷设置磁贴** —— 下拉控制栏 → 编辑磁贴 → 把「VAD 录音」拖进已启用磁贴：**点一次开始录音、再点一次结束录音**；录音时磁贴高亮并显示「停止录音」，状态由 `RecordingState` 实时驱动。㉜ **常驻通知压缩** —— 不再写「录制中」、不再显示文件扩展名，状态改由**磁贴同款录音图标**（状态栏小图标）与通知里的红色录音点表意；「停止录音」按钮保留并换成自有图标，整行压成 `● 第 N 段 · 日期时间 · 已录 时长`。㉝ 磁贴点击复用已有的透明中转 Activity（`ShortcutToggleActivity`），由**前台 Activity** 发起前台服务，规避 Android 12+ 的后台启动前台服务限制，权限检查 / 配置加载 / 提示全部复用。
>
> v1.8 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin / XML 资源 / Manifest / NDK CMake 全通过），APK `versionCode 9 / versionName 1.8`；`aapt dump badging` 与 `dump xmltree` 确认 `RecordTileService`、`QS_TILE`、`BIND_QUICK_SETTINGS_TILE`、`ACTIVE_TILE` 均已入包。

> **v1.9 本轮更新（实测反馈）**：㉞ **时长卡片按范围重排** —— 不再按「录制 / 保存」分卡，改为**左卡「总计」**（从开始录制算起，含前面所有已分割保存的分段）、**右卡「本段」**（从最后一个文件算起，前面的不算）；两张卡各自都给出**录制（白字，墙钟）**与**保存（绿字，人声）**两个数值，结构完全对称、行数一致，对照一眼可读。每张卡底部仍保留该范围内的「丢弃静音 / 节省」单行统计。㉟ **修复只有一段时「本段」比「总计」少 2 秒** —— 旧版本段墙钟从 `openNewFile()`（首个人声真正落盘）起算，漏掉了启动 `AudioRecord` 与开头静音的 1~2 秒；现把**第一段的分段起点锚定到会话起点**，与总计共用同一时钟，只有一段时两值**严格相等**；切割后分段起点重置为切割时刻，且 VAD 静音期尚未建新文件时本段照常计时、保存保持 0，不会闪回 00:00:00。㊱ **磁贴长按改为打开应用** —— 系统默认长按磁贴跳「应用信息」，现给 `MainActivity` 声明 `ACTION_QS_TILE_PREFERENCES` 过滤器，长按直接拉起主界面；单击仍是开始 / 停止录音。同时补上 `TOGGLEABLE_TILE` 元数据，让系统按双态开关正确处理磁贴。
>
> v1.9 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin / XML 资源 / Manifest / NDK CMake 全通过），APK `versionCode 10 / versionName 1.9`；`aapt dump xmltree` 确认 `QS_TILE_PREFERENCES` 过滤器与 `TOGGLEABLE_TILE` 已入包；布局新增 `tvSavedCurrent` 并完成 `findViewById` 引用闭环。

> **v1.10 本轮更新（实测反馈）**：㊲ **磁贴图标按录音状态亮 / 灭** —— 原先录音中与待机共用同一枚实心麦克风图标，只有标签和 ACTIVE/INACTIVE 高亮在变，控制栏里看不出是否在录。QS 磁贴图标的**颜色**由系统按状态着色，App 无法指定红或灰，因此改用**图形**区分：录音中用实心填充麦克风 `ic_qs_tile_record`（点亮），待机用新增的空心描边麦克风 `ic_qs_tile_idle`（熄灭），叠加系统状态着色后亮/灭一眼可辨，不受厂商 ROM 与深浅主题影响；Manifest 里磁贴默认图标也改为熄灭态，刚添加磁贴时不会误显示成「正在录音」。㊳ **磁贴状态主动刷新** —— ACTIVE_TILE 模式下系统默认只在点击时绑定磁贴，从常驻通知、桌面快捷方式或主界面启停录音时，磁贴可能停留在旧的亮/灭状态；现由 `RecordingService` 在录音开始与收尾完成时调用 `TileService.requestListeningState()` 主动请求重新绑定，`onStartListening` 立即按最新状态重绘图标，任何入口启停都能同步。㊴ 单击仍是开始/停止录音、长按仍是打开应用，两处行为不变。
>
> v1.10 验证：`assembleDebug` **BUILD SUCCESSFUL**；APK `versionCode 11 / versionName 1.10`；`aapt dump xmltree` 确认新增 `ic_qs_tile_idle` 已入包、磁贴服务默认图标指向熄灭态；dex 内确认 `requestUpdate` / `requestListeningState` 调用链。

> **v1.11 本轮更新（实测反馈）：修复「录音已停但通知/磁贴仍显示录音中」+ 增强保活**：㊵ **根因一·僵尸常驻通知** —— 旧版每 30 秒用 `NotificationManager.notify()` 刷新通知，会把 `startForeground()` 建立的前台服务通知**覆盖成一条普通 `setOngoing` 通知**，丢失 `FLAG_FOREGROUND_SERVICE`：进程被强杀后系统只自动移除「前台服务通知」，这条就成了删不掉的僵尸通知；`stopForeground(STOP_FOREGROUND_REMOVE)` 也不再可靠，且服务与前台状态解绑后优先级下降、更容易被回收。现改为**重复调用 `startForeground()` 更新同一 ID**（官方支持的更新方式），通知始终与前台服务绑定，进程一死系统自动清除。㊶ **根因二·磁贴假开启** —— `tile.state/icon/label` 是 **SystemUI 进程缓存**，App 进程死亡不会复位；而 `RecordTileService` 原先只读内存 `RecordingState`（随进程消失），强杀时 `finish()` 又来不及 `requestUpdate()`，磁贴便一直停在 ACTIVE + 实心图标。现引入**落盘心跳**：录音循环每 5 秒写一次时间戳，`Prefs.isAlive()` = 意图标记为真且心跳未超过 15 秒；磁贴按此判定亮灭，面板可见期间每秒重判，进程死亡后心跳超时即自动熄灭。㊷ **根因三·强杀来不及收尾** —— 划掉任务时原 `onTaskRemoved()` 只调异步 15 秒看门狗，进程常被连服务一起杀掉，`finish()` 根本没执行，于是「正在录音」标记、通知、磁贴全都没归位。现新增幂等的 `settleUiState()`，在 `onTaskRemoved` / `onDestroy` **同步**写盘「已停止」、移除通知、请求磁贴熄灭，再做耗时的文件收尾；进程启动第一时间由 `RecorderApp.onCreate` 清掉历史残留通知并请求磁贴重绘。㊸ **保活增强** —— `START_STICKY` 重启续录加固（明确不按心跳判死、拒绝恢复）、空服务实例防护、首次录音引导加入**电池优化白名单**（用户侧最有效的防后台查杀手段，跳系统设置列表页、不申请敏感权限）、Manifest 显式 `stopWithTask=false` 保证划掉任务时能收到回调同步收尾。㊹ 心跳用 `apply()` 异步落盘，避免在高优先级音频线程做同步 IO 导致采集丢帧；「停止」这类低频路径仍用 `commit()` 保证状态同步落盘。
>
> v1.11 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin / XML 资源 / Manifest / NDK CMake 全通过）；APK `versionCode 12 / versionName 1.11`；`aapt dump xmltree` 确认 `stopWithTask=false` 已入包；dex 内确认 `isAlive` / `beat` / `settleUiState` / `updateForegroundNotification` 调用链；源码包未新增文件，清单与 v1.10 一致。

> **v1.12 本轮更新：定时开关录音 + 时间播报（两个独立新功能）**
>
> **㊺ 定时开关录音** —— 设置页新增「定时开关录音」卡片，可添加**多条**任务，每条 = **时间点（精确到分钟）+ 动作（开始/停止）+ 重复规则（按周多选 / 仅一次指定日期）**。**到点先看当前真实状态，已经是目标状态就完全静默不操作**；幂等判断复用 v1.11 的 `Prefs.isAlive()` 落盘心跳（不用随进程消失的内存 StateFlow）。同一时刻多条任务时 UI 标红提示、**执行以「停止」优先**（更安全，避免误录）。关机期间错过的任务一律跳过、开机只重建未来闹钟、Doze 造成几分钟延迟仍执行。系统里**只挂「下一次最近任务」一个精确闹钟**，执行后链式重挂，避免 N 条任务常驻 N 个闹钟；开机 / App 升级 / 时间时区变化 / 精确闹钟权限变化 / App 启动 / 任务增删改 / 服务启停都会兜底重算，防止链断。常驻通知展开态显示「下次 08:00 自动开始」。任务表用**独立 JSON**（`ScheduleStore`），刻意不塞进 `RecordingConfig` 的 Serializable 结构，避开旧存档反序列化出默认值的兼容坑。
>
> **㊻ 为什么闹钟直连服务（关键平台约束）** —— Android 12(API 31)+ 禁止后台启动前台服务，官方豁免之一是「应用调用精确闹钟完成用户请求的操作」；但本项目 targetSdk 34，Android 14 对 **microphone 这类「使用中」权限**还有第二层限制：即使命中后台启动豁免，系统在**创建**服务时仍会检查 App 是否处于前台，否则抛 `SecurityException`。而「使用中」权限限制的豁免清单包含「**系统组件启动服务**」。因此用 `PendingIntent.getForegroundService()` 把闹钟交给 `AlarmManager`、由**系统组件**代为拉起 `RecordingService`，两层限制都合法命中；若改成 BroadcastReceiver 里自己 `startForegroundService()` 则不属于「系统组件启动」，Android 14 上定时「开始」会静默失效。权限 `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM` 都有声明，用户若关掉「闹钟和提醒」会自动检测并降级为不精确闹钟，设置页提供一键跳转引导。`ScheduleReceiver` 只做兜底重算、**绝不在 BOOT_COMPLETED 里启动录音 FGS**（Android 14 起明确禁止）。
>
> **㊼ 时间播报** —— 设置页新增「时间播报」卡片：本次录音**第一次真正有音频落盘**时，或之后**连续无写入达到设定阈值（1~180 分钟，默认 10）**后再次有落盘时，在该段人声**前面**插入一段「现在 X 点 Y 分」语音。播报写进录音文件、不外放、不被麦克风二次录入、不打断被录的人、不丢任何人声，WAV/MP3/M4A 走同一路径；**不会单独生成只含播报的文件，也不在纯静音期凭空出声**。语音是**内置离线片段**（edge-tts 预生成的 15 个中文数字/单位 PCM，共约 170 KB，放在 `assets/tts/`），运行时只查表拼接 + 线性重采样到当前采样率，**不联网、不依赖设备中文 TTS 引擎、息屏后台也稳定**；按规则拼「现在 14 点 32 分」，24 小时制、不带日期。播报前后各 200ms 静音、音量压低约 6dB；启动录音时主线程预热片段，**录音线程只做纯内存拼接，绝不在高优先级采集线程读磁盘**。静音计时用独立单调时钟 `lastWriteRealtime`（不复用会被切割归零的 `silentRun`）；播报如实计入时长统计，且刚写入的几帧不触发切割，避免把播报切成两半。VAD 关闭时全量录制无静音，只在第一次落盘播报一次。
>
> v1.12 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量源码零警告 / XML 资源 / Manifest / 两个 ABI CMake 原生编译全通过）；APK `versionCode 13 / versionName 1.12`；`aapt dump badging` 确认 `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM` / `RECEIVE_BOOT_COMPLETED` 权限入包、`dump xmltree` 确认 `ScheduleReceiver` 及 7 个广播 action 入包；APK 内确认 `assets/tts/` 15 个 PCM 片段全部打入；用 Python 复现短语规则验证 **24×60=1440 个时间点全部覆盖、零缺失片段**，拼接时长 2~4 秒，样例 WAV 经 ffprobe 确认格式正确。

> **v1.12.1（紧急修复）：开启时间播报后「一有人声就停止录制」**
>
> **根因** —— v1.12 在「首次真正落盘」时把整段报时 PCM（3~4 秒、约 5~6 万样本 / 10 万+字节）用一次 `encoder.write(pcm, pcm.size)` 送进编码器。而默认 M4A 的 `M4aEncoder` 把 MediaCodec 输入缓冲容量用 `KEY_MAX_INPUT_SIZE = frameSamples*2` 限死（16kHz、`FRAME_MS=20` 下 `frameSamples=320` → **仅 640 字节**），`ByteBuffer.put()` 直接抛 `BufferOverflowException`；MP3 的 LAME 输出缓冲按单帧设计，也有同类越界风险（WAV 直接写文件流，侥幸不受影响）。异常冒泡到 `recordLoop()` 的 `catch` 后走 `fail()` → `running=false` → `finally { finish() }`，整段录音立即结束、界面回到「已停止」。由于落盘只在 VAD 判为人声时发生，现象精确表现为**一有人声就停止**；`AnnounceSettings.enabled` 默认关闭，所以是**开启时间播报后必现**。
>
> **修复** —— ① 录音主循环新增 `writePcm()`，把任意长度 PCM 按采集帧大小分块写入，每块与正常逐帧采集同尺寸，WAV/MP3/M4A 都走原本已验证的安全路径；播报与人声帧统一经它写入，音频流仍是「播报 → 人声」连续。② 整段播报逻辑用 `runCatching` 隔离，并用实际写入样本数计时长/切割保护，**播报失败只跳过播报、绝不终止录音**。③ `M4aEncoder.write()` 增加按 `maxInputSamples`（= `KEY_MAX_INPUT_SIZE/2`）分块的前置保护，任何调用方将来再传大缓冲也不会越界。④ `ScheduleStore.nextHint()` 自我兜底返回空串，避免通知刷新这类辅助路径的异常冒泡杀死录音循环。
>
> v1.12.1 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / 两个 ABI CMake 原生编译通过）；APK `versionCode 14 / versionName 1.12.1`；用 JVM 复现 `ByteBuffer.allocate(640).put(10 万字节)` 抛 `BufferOverflowException`、按 640 字节分块后 **0 溢出 / 全量写入**，与修复前后行为一一对应；APK 签名 v2 校验通过，`assets/tts/` 15 个片段仍完整入包。

> **v1.12.2 本轮调整（实测反馈）：主界面去掉保存目录与 IMA 展示，信息收进两张时长卡**
>
> **㊽ 取消两行展示** —— 主界面底部「文件信息」卡里的「保存位置：…」与「IMA 上传：…（设置页可配置…）」两行整行删除，不再占位；**设置页里的保存位置选择与 IMA 上传配置功能完全不变**，只是主界面不再重复显示这些配置说明。
>
> **㊾ 剩余信息按范围分配进「总计 / 本段」** —— 底部卡整张移除，剩下的信息拆进上方两张时长卡，各加一行、行数依旧完全对称（`match_parent` 保证等高）：**总计卡**新增「共 N 段」（累计分段数，本就是全局量）；**本段卡**新增「当前文件名 · 当前大小」（或待机时「尚未生成文件」/「上一段：…」），正好对应「从最后一个文件算起」的语义。本段卡该行用 `ellipsize="middle"` 单行显示，长文件名保留首尾（含扩展名）与末尾大小，不会换行撑高卡片。原先「等待下一段人声」这句中转提示被精简掉（状态卡已有「录音中 / 静音已丢弃」，语义重复）。
>
> **㊿ 一屏不滑动** —— 高度上是**净减少**：删掉整张底部卡（约 84dp，含 4 行文字 + 上下 padding + margin），两张卡在同一水平行各加一行 9sp 文字，该行只增高约 14dp，**净减约 70dp**，主界面比上一版更宽松；三个等权弹性 Space 与 `fillViewport` 的 ScrollView 兜底逻辑保持原样，常见手机仍是一屏，小屏/大字体才由 ScrollView 接管。
>
> v1.12.2 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / XML 资源 / 两个 ABI CMake 全通过）；APK `versionCode 15 / versionName 1.12.2`；全项目 grep 确认 `tvOutputRoot` / `tvUploadInfo` / `tvCurrentFile` / `tvFileInfo` 四个旧 id **零残留**，新增 `tvTotalCount` / `tvSegmentFile` 完成 `layout id ↔ findViewById ↔ render` 引用闭环；`ExternalStore` 失效 import 已清理；APK 清单与 v1.12.1 一致，`apksigner verify` v2 通过。

> **v1.12.3 本轮调整（实测反馈）：设置页说明通俗化 + 全部改为 ⓘ 点击展开**
>
> **㊿ 说明文字改成大白话** —— 设置页 21 段灰色说明全部重写，去掉 `fsync` / `flush` / `ADTS` / `remux` / `LSTM` / `P(人声)` / 重采样 /「落盘」等黑话，改成日常说法与短句；长说明用换行分段，不再一整坨。**顺带纠正两处与实现不符的旧文案**：① 旧文案写「WAV 每 5 秒回写文件头并 fsync、MP3 每 5 秒 flush + fsync」，实际 `WavEncoder` / `Mp3Encoder` 的 `FSYNC_INTERVAL_MS = 30_000L`，**fsync 已节流到 30 秒一次**（每 5 秒只做回写头 / flush），新文案统一表述为「每隔几秒就存一次」；② 旧文案写「意外退出最多只丢最后 2 分钟」，但 `sync()` 每 5 秒固定 flush、ADTS 每帧自带头、`M4aMerger` 能逐帧读到被截断分片的最后一个完整帧，**真实丢失窗口只有最后几秒、且与固化间隔无关**，新文案据实说明「不用为了保险特意调到 1 分钟，录很久想停得快反而可以调大」，并明确「WAV 和 MP3 不受这个设置影响」。
>
> **ⓘ 点击展开** —— 设置页**所有灰色说明性文字默认不显示**，每个区块标题右侧只留一枚可点击的 ⓘ 图标，点一下展开该区块全部说明、再点收起；ⓘ 未展开时半透明、展开后高亮，`contentDescription` 同步在「查看说明 / 收起说明」间切换，兼顾无障碍。底部「改完自动保存…」也配独立 ⓘ，全页共 11 枚。**字段标签、单位（分钟 / MB）、动态状态值（暂无定时任务、尚未配置、下次定时）与权限警告保持常显**——它们不是说明，折叠会让界面失读。实现上用 `android:tag="hint"` / `"hintToggle"` 标记，Kotlin `setupHintToggles()` 按根容器 [R.id.settingsRoot] 的子节点顺序把「标题行 ⓘ」与「紧随其后的卡片内说明」自动配对，不写死 21 个 id；以后新增说明只要在 XML 打 tag 就自动生效。原先数据安全 / 人声检测卡片里 2 枚纯装饰 ⓘ 已一并移除。
>
> v1.12.3 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / XML 资源 / 两个 ABI CMake 全通过）；APK `versionCode 16 / versionName 1.12.3`；XML 解析通过且 `tag=hint` 21 处、`tag=hintToggle` 11 处、`visibility=gone` 说明 21 处、`ic_info` 引用 11 处；旧说明文案全项目零残留；`R.id.settingsRoot` 完成 `layout id ↔ findViewById` 引用闭环。

> **v1.13 本轮更新：静音完全不推理（省电）+ IMA 同步四态、按天全选、批量上传**
>
> **「静音」的定义（按实测反馈确认）** —— 指**没人在说话**，哪怕环境一直有底噪；不是「一点声音都没有」。真机确认智能场景已自动判为「嘈杂」档且静音识别正常，因此**没有改动** VAD 阈值、智能场景、噪声底自学习等既有识别链路。
>
> **① 睡眠档：静音时一次模型都不跑** —— 智能检测频率原有的 `1 → 1/2 → 1/3` 阶梯之后新增**睡眠档**：连续 30 秒无「确凿人声」、电平平稳、不在充电 / 观察窗 / 冷却中时，`AdaptiveDecimation` 返回 `LEVEL_SLEEP`，`RecordingService` 让 `SileroVad.setSleeping(true)`，LSTM **完全不推理**，只保留每帧本来就要算的 RMS 电平当哨兵。**关键不变量**：睡眠期间 `process()` 把人声概率**归零**——若沿用上一次的高概率，`SmartVad` 会误判为人声并持续写盘，比多跑几次推理糟得多；归零后状态机稳定停在 SILENCE，`pre-roll` 环形缓冲仍逐帧保存字头。有人开口时平滑电平高出稳态底噪 10dB 且连续 3 帧（或概率抬升）→ 先退回 1/3 推理、随即开 200ms 全频观察窗，`setSleeping(false)` 重置窗口计数让下一个满窗口立即推理，配合 `pre-roll` 补录字头。**稳态底噪越平稳越容易睡着**；起伏底噪会频繁触发哨兵、退回 1/3 档，此时只是省电收益变小，识别与写盘行为完全不变。主界面状态条显示「睡眠」并在行尾单独显示「静音 Ns」便于自查。静音计时加上 1 小时上限，避免 7×24 长跑把 `Int` 累加溢出。
>
> **② IMA 同步标识四态** —— 文件列表每行的同步控件由「红云 / 转圈 / 绿云」扩为**未同步 / 待同步 / 正在同步 / 已同步**四态：未同步=红云（点击立即同步）；**待同步=橙色上传图标**（点了上传、在持久化队列里排队，含自动上传排队与退避等待）；**正在同步=确定性圆环**，按该文件**真实上传字节**从 0 走到 100，**转满一圈即这一个文件传完**，随后停留 600ms 再变绿云；已同步=绿云（点击从云端删除）。进度链路：`ImaApi.putToCosOnce()` 把原来的 `copyTo` 改为 64KB 分块写并回调字节进度，与 `create_media` / `add_knowledge` 一起映射成 1/3/3~92/94/96/100（`setFixedLengthStreamingMode(len)` 要求总写入字节严格等于 `len`，分块后完全一致）；`SyncStatus` 作为进程内状态总线用「不可变快照 + @Volatile」把 IO 线程的状态送到主线程；文件列表每 120ms 只对**发生变化的行**做 payload 局部刷新，不整表重绘、不打断播放进度条与拖动。失败 / 超限跳过 / 源文件消失会清除运行时状态，回落到未同步或待同步，绝不留下假进度。
>
> **③ 一键选整天 + 一键批量上传** —— 每个日期标题行右侧新增「全选本日」，点一次把该天全部文件加入多选（未进入多选时自动进入），该天已全选时再点一次即取消；长按菜单新增「上传到 IMA（N）」，**只把未同步的选中项**入队并激活，已同步的自动跳过并提示跳过数。批量走 `ImaUploader.syncBatch()`：`force=true` 忽略 WiFi / 充电限制、`requireEnabled=false` 不要求开启自动上传，用户主动点了就立刻传；上传互斥由「拿不到锁直接丢弃」改为**最多短等 2 秒串行化**（只跑在 IO 线程），避免自动轮询与手动批量撞车后要等下一次 60 秒扫描。队列里其余文件自然停留在「待同步」，逐个流转成圆环→绿云。
>
> v1.13 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / XML 资源 / 两个 ABI CMake 全通过）；APK `versionCode 17 / versionName 1.13`；静态自检确认 `pbSyncSpin` / `btnSelectDay` / `miUpload` / `ivMenuUpload` / `tvMenuUpload` 完成 `layout id ↔ findViewById` 引用闭环，4 个新布局 XML 均可解析；睡眠档 `LEVEL_SLEEP → setSleeping → 状态条` 与进度 `onProgress → SyncStatus → bindSync` 两条调用链完整。

> **v1.13.1 本轮调整（实测反馈）：状态行「静音多少秒」被截掉**
>
> **现象 / 根因** —— 状态行是 `singleLine + ellipsize="end"`，而「静音 Ns」被拼在整行**最末尾**，于是超宽时最先被省略号吃掉，截图里只剩「检测：睡眠(不推理) · 静…」。按 360dp 宽机型估算，旧文案约 278~300dp、可用仅约 226dp，必被截断。
>
> **① 秒数独立成不省略的徽标** —— 状态行改为横向两栏：左侧 `tvSmartStatus` 弹性占宽、允许尾部省略；右侧新增 `tvSilentSec`（绿色加粗「静音 Ns」）固定宽度、**永不省略**。于是任何屏宽 / 大字体下，先被压缩的都是状态描述，用户关心的秒数始终完整可见。仅在「智能检测频率 + 正在录音」时显示，待机 / VAD 关闭 / 手动档收起让左侧占满整行。
>
> **② 控制字数** —— 智能场景名由 `智能「默认均衡」` 压成 `智能·默认均衡`（去全角引号）、识别中占位由 `智能(识别中)` 压成 `识别中`；档位名 `睡眠(不推理)` / `全速(观察)` / `全速(人声)` 压成 `睡眠` / `观察` / `人声`（括号是解释性文字，秒数徽标已能说明静音多久）；手动待机 `智能(静音省电)` 压成 `智能省电`；分隔由全角 ` │ ` 改为半角 ` · `。
>
> **③ 控制大小** —— 字号 11sp → 10sp，并启用 `autoSizeTextType="uniform"`（10sp→8sp、步进 0.5sp）随可用宽度自适应缩小；`singleLine` 改 `maxLines=1` 以兼容自动缩放，尾部 `ellipsize="end"` 保留作最后兜底。离线宽度仿真：8 种状态组合在 360dp 机型上全部完整显示（最紧的「充电全速」自动降到 9.5sp = 166dp < 173.5dp），旧版两种组合均 278~300dp 溢出。
>
> v1.13.1 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / XML 资源 / 两个 ABI CMake 全通过）；APK `versionCode 18 / versionName 1.13.1`、v2 签名校验通过；`aapt2 dump resources` 确认 `tvSilentSec` 新 id 入包，`dump xmltree` 确认 `autoSizeTextType=uniform` / `10sp→8sp` / `maxLines=1` / `visibility=gone` 全部编译进布局。

> **v1.14 本轮改造：定时精确到秒 + 新增「切段续录」动作 + 停止改静音点停**
>
> **① 时间精确到秒** —— `ScheduleRule` 新增 `second` 字段；WEEKLY 时间点 `set(Calendar.SECOND, second)`、ONCE 格式由 `yyyyMMddHHmm` 改 `yyyyMMddHHmmss`；列表 / 下次提示统一 `HH:mm:ss`；同刻冲突检测由 `minuteOfDay` 改 `secondOfDay`；设置页 TimePicker 旁新增秒 `NumberPicker`（0~59）。**向后兼容**：旧任务 JSON 无 `second`，`optInt("second", 0)` 读出来仍是整分钟。闹钟调度层本就用毫秒时间戳，未改动。
>
> **② 新增第三种动作 `SPLIT`（切段存文件、继续录）** —— 这正是「到点把前面录的封口成一个文件、再从这一刻接着录」的诉求。它**不停止录音线程、不重建麦克风 / VAD / 编码器**，只在录音循环里置一个 `splitRequested` 标志，由录音线程在最近的**静音安全点**（`vad.isSafeSplitPoint`，与场景改参、智能切割同一判据）调用现成的 `closeCurrent()` 封口上一段、重置分段基准，下一个人声帧自动 `openNewFile()` 开新文件。因此从根上不存在「停止 + 下一秒开始」两个线程交错、旧收尾 `finish()` 清掉新录音状态的竞态。未录音时 SPLIT 返回 NOOP。
>
> **③ 停止录音改为静音点停** —— 手动停止按钮 / 通知 / 定时 STOP 统一走 `requestStopAtSafePoint()`：只置 `stopRequested` 标志 + 20 秒兜底截止时间，录音线程在静音安全点才 `running=false`，`finally` 里 `closeCurrent` 安全收尾，**不切断正在说的话**。连续说话始终等不到静音点时，看门狗到兜底时刻强制停。VAD 关闭（全量录制）时无「句子」概念，任意帧即安全点，不会白等 20 秒。`onTaskRemoved` / `onDestroy` 等进程将死的路径仍走立即 `stopRecording()`（同步落盘 + PartRecovery 兜底）。
>
> **④ 同秒优先级 STOP > SPLIT > START** —— `ScheduleAction.priority()` 定义权重，`onAlarmFired` 取同秒任务中优先级最高者；同刻 STOP+SPLIT 时录音线程先切段再停，两段数据都不丢。
>
> **预期边界**：时间点是「设置值精确到秒」；Android Doze / 各 ROM 下精确闹钟仍有几百毫秒到数秒抖动，从拉起服务到真正出声另有初始化耗时，故不承诺录音边界卡在某一秒的零头。切段 / 停止都会顺延到最近静音点（不切句），因此文件边界比设定时刻晚几秒属预期。
>
> v1.14 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / XML 资源 / 两个 ABI CMake 全通过）；APK `versionCode 19 / versionName 1.14`、v2 签名通过；`aapt2` 确认 `dialogSecondPicker` / `rbActionSplit` 新 id 入包、dex 内新文案齐全，旧 API（`conflictMinutes` / `minuteOfDay` / 短格式）零残留；离线仿真覆盖 WEEKLY/ONCE 秒级计算、旧任务兼容、同秒分组、优先级决策、静音点闸门（说话中 / 静音不足 / 静音 3 帧 / 播报保护期 / VAD 关闭）全部符合预期。

> **v1.14.1 本轮改造：定时任务列表按时间升序显示**
>
> 设置页「定时开关录音」的任务列表改为按**设定时间从早到晚**排列（`ScheduleStore.load()` 后 `sortedBy { secondOfDay }`，精确到秒）。排序只作用于显示：用稳定排序，同一秒的多条任务保持原添加顺序；不修改存储顺序，不影响闹钟调度、冲突消解与优先级决策。
>
> v1.14.1 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告）；APK `versionCode 20 / versionName 1.14.1`、v2 签名通过。

> **v1.14.2 本轮改造：已设定时任务可点击修改**
>
> 任务列表每行现在**可点击**，点进去即可编辑该任务（标题显示「修改定时任务」）。原有的「添加」对话框被改造成新增/编辑复用：编辑时**预填**原任务的时分秒、动作、重复方式、周几勾选与仅一次日期，保存时按**原 id 整条替换**（`ScheduleStore.update()`），因此启用/停用状态与任务身份都保留，不会被误建成一条新任务。行内的开关与删除按钮各自消费点击，不会误触进编辑。
>
> v1.14.2 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告）；APK `versionCode 21 / versionName 1.14.2`、v2 签名通过；`ruleRow` 资源 id 与「修改定时任务」文案入包，源码中旧方法名零残留。

> **v1.14.3 本轮改造：两张时长卡第二行改为显示具体起始时刻**
>
> 总计卡「从开始录制算起」、本段卡「从最后一个文件算起」两行，录音时改为显示具体起始时刻，格式与文件名一致：`从20261118_1800开始录制`。总计取**会话采集起点**（`sessionStartWall`），本段取**当前分段起点**（`pendingStartWall`，与「本段录制」时长同一基准、切段时同步重置）；待机时（起始墙钟为 0）保留原文案，不显示 1970 / 空白。两行均 `maxLines=1 + ellipsize=end`，字号维持 9sp，不撑破一屏布局。
>
> v1.14.3 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告）；APK `versionCode 22 / versionName 1.14.3`、v2 签名通过；`tvTotalSince` / `tvSegmentSince` 资源 id 与日期格式入包，格式仿真输出与文件名前缀一致。

> **v1.14.4 本轮修复：锁屏后台麦克风被掐断导致「时长涨却全是静音」**
>
> **根因**：锁屏一段时间后，部分 ROM 撤销后台麦克风访问（隐私指示器熄灭），`AudioRecord` 持续返回**全 0 缓冲区**（`read>0`，不触发空读保护、不 fail），VAD 判静音丢弃 → 文件无声；但墙钟 `now - startedAt` 照走 → 界面「录音中、时间涨、却只有静音」。回前台系统恢复访问后，原 `AudioRecord` 实例通常不会自动重新采集，于是继续无声。
>
> **① 掐断检测 + 采集自愈**：在电平计算处检测连续**精确全 0** PCM（真实麦克风即使安静也有量化底噪，不会连续数秒全 0），累计达阈值（6 秒）即判定被掐断 → 周期性 stop/release 并重建 `AudioRecord`（每 3 秒重试）直到读到有效音频；读到非 0 即判定恢复、撤销标记。检测阈值 6 秒足够避开启动/切换瞬间的零帧。
>
> **② 挂起期不计时**：维护 `suspendedMs`（累计挂起）与 `suspendedSoFar()`（含进行中的挂起段），墙钟与本段时长都扣除挂起期；判定掐断时把起点**回退到掐断真正开始时刻**（`now - 连续全 0 时长`），连检测延迟也不计入。分段时同步 `segmentSuspendedBaseline`，保持「只有一段时本段=总计」不变。掐断期状态行显示「麦克风在后台被暂停 · 正在自动恢复（此段不计时）」。
>
> **③ 收尾加固**：`recordLoop` 的 `finally` 中 `closeCurrent()` 加 `runCatching`，任何封口/remux/复制异常都不能挡住后面的 `finish()`（清状态 / 通知 / 磁贴 / WakeLock / stopSelf），杜绝「僵尸录音中」；已写分片仍由 PartRecovery 兜底。
>
> v1.14.4 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告）；APK `versionCode 23 / versionName 1.14.4`、v2 签名通过；掐断提示文案入 dex，检测/恢复/计时扣除关键符号源码闭环；仿真覆盖掐断 30s / 7s / 全程 / 2s（低于阈值不计），扣除后界面时长与理论值精确一致。

> **v1.15 本轮改造：抢占恢复 + 覆盖安装磁贴 + 异常停止告知 + 后台隐藏**
>
> **① 别的 App 抢占麦克风后能自动恢复**：v1.14.4 只识别「全 0 静音」（ROM 后台掐断），但来电/录像/语音消息等抢占时，`AudioRecord.read()` 往往返回**负值错误码**、或系统先发**音频焦点丢失**——旧版把负值当空读、10 次后直接 `fail()` 停录，于是「被抢占就直接停、再也不恢复」。本版新增三路检测统一走「不可用挂起 → 周期重建 → 信号全清自动续录」：精确全 0、连续 `read<=0`、音频焦点丢失（注册 `OnAudioFocusChangeListener`，请求 `AUDIOFOCUS_GAIN_TRANSIENT` 以进入焦点持有者名单）。挂起原因分为「后台暂停 / 被其它应用占用」，状态行分别提示；挂起期与 v1.14.4 一样不计时。真故障设 30 秒兜底才停录，避免无限静默。
>
> **② 覆盖安装后磁贴不再假亮**：`MY_PACKAGE_REPLACED` 广播到达时主动 `Prefs.setRecording(false)` 清录音意图+心跳、取消通知、请求磁贴刷新——消除升级后 15 秒宽限期内「录音早停、磁贴仍亮」的假状态；并落盘「应用被覆盖安装」事件。
>
> **③ 非正常停止及时通知 + 下次打开弹窗**：新增 `StopEventStore`（SharedPreferences 落盘最近一条未确认事件）。所有异常停止路径（`fail` / 被划掉 / 覆盖安装 / 强杀兜底）记录**原因 + 时刻 + 详情**；进程还活着时用一条高优先级通知即时告知「录音意外中断」；进程已死来不及通知的，下次打开 App 弹窗展示停止时间、原因，以及**当前是否已恢复**（被抢占后已续录的显示「现已恢复」），用户点「知道了」后清除。强杀且无明确事件的，用「录音意图仍在但心跳超时」兜底判定为「进程被结束」。
>
> **④ 后台隐藏功能**：主界面顶栏新增「眼睛划掉」图标按钮，点击弹引导——先在最近任务界面**锁定**本应用卡片、并加入**忽略电池优化**白名单（均可跳系统设置页），完成后「隐藏」即 `moveTaskToBack` 退到后台、录音继续，增强保活。
>
> v1.15 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告）；APK `versionCode 24 / versionName 1.15`、v2 签名通过；`ic_hide`/`btnHide` 资源入包，7 条新文案入 dex；仿真覆盖来电抢占（read 负值）、录像抢占（焦点丢失）、锁屏静音、真故障 30s 兜底、短暂抢占 2s 五类场景，挂起扣除与恢复判定全部符合预期。

> **v1.15.1 本轮修复（实测反馈）**
>
> **① 中断弹窗文案去歧义**：v1.15 弹窗末句「当前未恢复录音」把「上次文件是否保存」与「此刻是否开始录音」混成一句，用户分不清是上次录音丢了还是没点开始。现拆成两句独立陈述：**「上次录音最后保存至 yyyy-MM-dd HH:mm:ss（已保存的分段不会丢失）」**（无分段则明确说「未产生已保存的分段」）与 **「当前状态：已开始录音/未在录音」**。为此新增落盘字段 `Prefs.lastSavedWall`：录音循环采集正常时每次心跳（5s）刷新一次墙钟、每次分段封口（closeCurrent）再写一次最终时刻；被强杀 / 覆盖安装来不及封口也有准确时间，挂起期不刷新以免虚报。
>
> **② 修复 Android 17「隐藏到后台」失效**：旧版在 `AlertDialog` 按钮回调里直接 `moveTaskToBack(true)`，此刻弹窗尚未 dismiss、窗口焦点仍在弹窗上，Android 17(API 37) 的 ActivityManager 会把这次调用判定为非焦点/后台请求而静默丢弃。现用 `decorView.post` 把动作推迟到弹窗关闭、焦点回归 Activity 之后；并加双保险——`moveTaskToBack` 返回 false（非 task 根 / 被系统策略拦下）时，再发一条「回桌面」意图（`ACTION_MAIN` + `CATEGORY_HOME`，用 `resolveActivity` 锁定默认桌面避免弹选择器；用户此刻在前台点击，非后台启动，不受 BAL 限制）。两条路径都只压后台、不结束前台服务，录音继续。
>
> v1.15.1 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告，两个 ABI 的 CMake 原生编译通过）；APK `versionCode 25 / versionName 1.15.1`、v2 签名通过；dex 内确认 6 条新弹窗文案入包、旧句「当前未恢复录音」零残留，`setLastSavedWall`/`lastSavedWall`/`hideToBackground`/HOME 常量调用链齐全；两种弹窗状态（已恢复 / 未恢复且无分段）文案仿真符合预期。**仍需真机验证**：Android 17 上隐藏是否确实退到后台、锁定后台 / 忽略电池优化后在目标 ROM 上的实际保活效果。

> **v1.15.2 本轮修复（实测反馈）**
>
> **① 覆盖安装弹窗「原因错误 + 状态自相矛盾」**：v1.15.1 用户在录音中覆盖安装后重开，弹窗原因显示「麦克风被其它应用占用」而非「应用被覆盖安装或更新」，且按钮明明是「开始录音」（未在录音）却提示「已开始录音，正在继续」。两处独立根因：
> - **原因错**：`maybeEnterMuted()` 进入可恢复挂起时就**预写**一条 `MIC_PREEMPTED`（详情「已自动尝试恢复…」），短暂抢占恢复后也不清除；覆盖安装强杀旧进程，这条临时事件成了最后落盘原因。而升级接收器旧版只在 `wasRecording` 仍为真时才写 `APP_REPLACED`，常被旧进程收尾清标记抢先，来不及覆盖。现：①去掉挂起时的预写事件（真正停录才由 `fail()` 落盘）；②升级接收器改为「意图标记 / 5 分钟内心跳 / 已有未确认事件」任一命中即写 `APP_REPLACED`，稳定覆盖临时原因。
> - **状态错**：弹窗旧版用 `Prefs.isAlive()`（残留陈旧心跳会误判在录），按钮用 `RecordingState.state.value.recording`。现弹窗改为与按钮同源的 `RecordingState`，二者永不矛盾。
>
> **② 「隐藏」后最近任务里仍能看到本应用**：v1.15.1 的 `moveTaskToBack` 只把任务压到栈底，最近任务列表仍有卡片，并非真正隐藏。现改用 `finishAndRemoveTask()`：结束当前任务并从最近任务移除、返回桌面，前台录音服务不受影响（`stopWithTask=false`）。`finishAndRemoveTask` 会触发 `onTaskRemoved`，原本会按「划掉」停录；为此新增 `Prefs.markIntentionalHide/consumeIntentionalHide`（带 10s 窗口的落盘标记），服务在 `onTaskRemoved` 中消费到标记即跳过停录/清心跳，做到「界面从最近任务消失、录音继续」。仍用 `decorView.post` 推迟到弹窗 dismiss 后执行，规避 Android 17 焦点丢失。
>
> v1.15.2 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告，两个 ABI 的 CMake 原生编译通过）；APK `versionCode 26 / versionName 1.15.2`、v2 签名通过；dex 内确认 `APP_REPLACED` 详情 / 隐藏 Toast / 隐藏守护日志入包，临时预写文案「已自动尝试恢复…」零残留，`markIntentionalHide`/`consumeIntentionalHide`/`finishAndRemoveTask`/`intentional_hide_ms` 调用链齐全；两场景仿真（覆盖安装事件覆盖 + 当前状态同源、隐藏守护 0ms/3s 命中而 60s 陈旧标记不误伤划掉）符合预期。**仍需真机验证**：覆盖安装广播到达时序、Android 17 上 `finishAndRemoveTask` 的实际移除效果与录音在后台的持续保活。

> **v1.16 本轮修复（实测反馈）**
>
> **「隐藏多任务卡片」改为持久化开关 + 永久隐藏**：v1.15.2 用 `finishAndRemoveTask()` 一次性移除当前 task，重新打开 App 新建 task 后卡片恢复，用户明确要「永久隐藏 + 自由开关」。现新增落盘开关 `Prefs.hideFromRecents` 与工具类 `RecentsHelper`：通过官方 API `ActivityManager.AppTask.setExcludeFromRecents()`（API 21+）把本应用所有 task 设为「不进入最近任务」，并在 `MainActivity` 的 `onCreate`/`onResume` 每次重新应用——于是新建 task 也会被排除，实现真正「永久隐藏」；关闭开关立即恢复显示。全程不改桌面图标、不触发 `onTaskRemoved`、不影响前台录音服务，仍可用桌面图标 / 磁贴 / 通知 / 定时 / 快捷方式正常打开。右上角隐藏入口改为带开关的设置对话框（开关即时生效 + 「隐藏界面」退后台 + 电池优化引导）；「隐藏界面」只用 `moveTaskToBack` 压后台，不再用一次性的 `finishAndRemoveTask`。旧的主动隐藏标记逻辑保留为兼容兜底。
>
> v1.16 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告，两个 ABI 的 CMake 原生编译通过）；APK `versionCode 27 / versionName 1.16`、v2 签名通过；dex 内确认开关标题 / 开关说明 / 开闭 Toast / 「隐藏界面」文案、`RecentsHelper`/`setExcludeFromRecents`/`getAppTasks`/`hideFromRecents` 调用链齐全，旧 `finishAndRemoveTask` 零残留；两场景仿真（开启后连续 3 次新建 task 始终隐藏、关闭后恢复且新建 task 保持显示）符合预期。**仍需真机验证**：目标 ROM 上 `setExcludeFromRecents` 对最近任务卡片的隐藏效果、开关关闭后的恢复显示。

> **v1.16.1 本轮修复（实测反馈）**
>
> **① 永久隐藏态下录音约 10 秒被误停、误报「后台被划」**：v1.16 的「永久隐藏」用 `setExcludeFromRecents(true)` 把 task 移出最近任务，部分 ROM（含 Android 17）会因此回调 `onTaskRemoved`；而 v1.16 移除了 `finishAndRemoveTask`，没人再调用 `markIntentionalHide`，导致 `onTaskRemoved` 里的主动隐藏标记判断恒为 false，把「隐藏导致的移除」误判成「用户划掉后台」，落盘 `TASK_REMOVED` 并停录。用户看不到卡片、无从划掉，故可稳定复现。现在：`onTaskRemoved` 只要检测到 `Prefs.hideFromRecents` 为开（卡片不可见，任何移除都不可能是划掉）或命中主动隐藏标记，即保住录音继续跑、不落盘划掉事件；未开隐藏的真实划掉仍照常停录告知。进程真被杀仍由 `START_STICKY` + 心跳自愈恢复。
>
> **② 录音中进入程序、时间冻结不动（但能停止保存）**：两个叠加根因——(a) 麦克风挂起期 `wallMs = now − startedAt − (now − muteStartedAt)` 中 `now` 被约掉，时间恒为定值；(b) 解除挂起旧版要求 `!audioFocusLost`，而部分 ROM 退后台时撤销音频焦点却不回调 `AUDIOFOCUS_GAIN`，`audioFocusLost` 永远为 true，挂起再无法解除，时间永久冻结（服务仍活着，所以能停止、能保存）。现在：连续读到 `FOCUS_STALE_AUDIO_MS`(600ms) 有效音频即判定焦点标志过时并复位，以「麦克风真实在读数据」为准解除挂起；同时在 `read<=0` 抢占分支补一次轻量 UI 刷新（`continue` 原本会跳过末尾刷新块），挂起期间明确显示「等待恢复」而非假死。真被抢占时 read 为负 / 全 0、不累计有效音频，不会误解除。**配套**：挂起解除后时间恢复走动。
>
> v1.16.1 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告，两个 ABI 原生编译通过）；APK `versionCode 28 / versionName 1.16.1`、v2 签名通过；dex 内确认隐藏态任务移除日志 / 焦点过时复位日志 / 占用等待文案入包，`hideFromRecents`/`consumeIntentionalHide` 调用链齐全；两场景仿真（隐藏态 onTaskRemoved 保住录音、未开隐藏真划掉仍停录、陈旧标记不误伤；焦点卡住旧版时间冻结 0→0ms 对修复版 0→3980ms 恢复走动、全 0 真抢占不误解除）符合预期。**仍需真机验证**：目标 ROM 上 `setExcludeFromRecents` 触发 `onTaskRemoved` 的时机、以及音频焦点撤销不归还的机型上时间是否恢复走动。

> **v1.16.2 本轮修复（实测反馈）**
>
> **「录音中点『全部文件』有时导致当前录音结束」**：确属真实 bug，且能解释「不稳定复现」。根因在 `FileListActivity.loadList()` 每次进入都调用 `PartRecovery.recover()`，而该恢复函数只靠「文件 mtime 在 1.5s 内没变」判定「上次崩溃残留」。但 VAD 静音期根本不写盘、WAV 每 5s 才回写一次头（`SYNC_INTERVAL_MS=5000`），**正在写入的活跃文件 mtime 会停更数秒**。此时点进「全部文件」，`recover()` 就把活跃 `.part` 误判成崩溃残留 → WAV/MP3 直接 `renameTo` 改名、M4A 把 `.parts/` 分片 `merge` 后 `deleteRecursively` 删除；录音服务仍持有旧路径继续写，写盘或收尾抛异常冒泡到 `recordLoop` 的 catch，停掉整段录音。只有恰好在静音间隙点进来才触发，故「有时发生、不稳定复现」。
>
> 修复：`loadList()` 先用 `Prefs.isAlive()`（基于心跳、与磁贴/自愈同源的「此刻真在录音」权威信号）判断——录音进行中**完全跳过** `PartRecovery`，并把 `recoveredCount` 置 0（仅影响「已自动恢复 N 个」的提示文案）。残留恢复已由 `RecorderApp`（进程启动）与 `recordLoop`（服务启动）两处覆盖，跳过这里不会漏恢复。恢复函数本身不动，避免影响那两处安全的启动时机。
>
> v1.16.2 验证（`assembleDebug` 结果见文末构建校验）：APK `versionCode 29 / versionName 1.16.2`。**仍需真机验证**：录音静音间隙点「全部文件」不再中断本段录音、且上次崩溃残留仍能被正常恢复。

> **v1.16.3 本轮改进（实测反馈）**
>
> **「起点 18:00、现在 23:07，却只录了 24 分钟」——并非切割 bug，是麦克风长时间挂起被静默吞掉**：复核数字确认——`wallMs = (now − startedAt) − suspended`，`startedAt`=会话起点（18:00，进程未重启，故起点显示正确），而 `suspended` 累计了约 4h42m 的「麦克风挂起」被从时长扣除；保存 11:46 + 丢弃静音 12:52 = 24:38 与"录制 24:39"吻合，说明真正有效录音就这 24 分钟。触发链：18:00 后麦克风被系统静音 / 被其它 App 抢焦点 → 判为「可恢复挂起」→ 挂起期不计时不写数据、磁贴靠心跳恒亮「在录」、通知无异常提示 → 22:4x 用户进 App 点亮屏幕、麦克风恢复，计时从冻结值续涨到 24 分钟。原设计对**长时间**挂起没有任何显式告知，用户误以为录了 5 小时。
>
> 按确认的三方向实现：
> - **① 显式告警 + 落盘事件**：挂起持续超过 `LONG_MUTE_ALERT_MS`(60s) 即落盘 `MIC_LONG_MUTE` 事件（详情写明约漏录多久），下次打开 App 弹窗明确告知；同时写 `Prefs.longMute`，通知栏与磁贴副标题显示「⚠ 麦克风异常 · 已挂起 XhXm 未录」，不再恒显"正在录音"。恢复 / 停止录音即清标记。
> - **② 挂起前后自动分段**：越过阈值那一刻 `closeCurrent()` 封口挂起前的音频为独立文件，恢复采集时重置分段基准、下一帧人声进入全新文件——避免相隔数小时的音频挤在同一个文件里。
> - **③ 界面显示累计丢失时长**：`RecordingState` 新增 `suspendedDurationMs`/`longMuteActive`，主界面「总计/本段」两卡各加一行「⚠ 已挂起 X 未录」（挂起中红色、恢复后次要色仍可见），全程能看到漏录缺口。
>
> v1.16.3 验证（`assembleDebug` 结果见文末构建校验）：APK `versionCode 30 / versionName 1.16.3`。**仍需真机验证**：长时间挂起（如锁屏被 ROM 静音）时磁贴/通知/主界面是否正确显示异常态、漏录时长是否准确、恢复后是否另起新文件、以及下次开 App 的中断弹窗文案。

> **v1.0 公开发布版**：从内部迭代版整理为可分享的正式包。① **包名** `com.example.vadrecorder` → `com.vadrecorder.app`（源码目录、所有 package/import、action 常量、`${applicationId}.fileprovider` 一并迁移）；② **版本号** 显示版本归 `1.0`、内部 `versionCode 31`（高于旧版 30，可直接覆盖安装、数据不丢）；③ **右上角改为单一菜单键**，展开「设置 / 帮助 / 赞赏」三项；④ **新增「帮助与指南」页**——分「快速上手 / 核心功能 / 后台与保活 / 数据安全 / IMA 进阶 / 按场景设置指南」逐条完整介绍；⑤ **新增「赞赏」页**展示赞赏码；⑥ **「隐藏多任务卡片」从主界面迁入设置页**「后台与隐藏」章节（永久隐藏开关 + 隐藏到后台 + 忽略电池优化入口）；⑦ 清理遗留：删除未引用的 `ic_save` 图标、设置页失效文案「主界面右上角图标可换深浅色」及其孤立 ⓘ。其余功能逻辑一律保持现状。
>
> v1.0 验证：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin / XML / Manifest / NDK 全通过，零警告）；APK `versionCode 31 / versionName 1.0`、`aapt dump badging` 包名 `com.vadrecorder.app`、v2 签名通过；确认旧包名字符串清零、`HelpActivity`/`DonateActivity` 已入 Manifest 与 dex、赞赏码图片入包。注意：包名变更意味着系统将其视为**新应用**，与旧 `com.example.vadrecorder` 是两个独立 App（旧版数据不自动迁移）；本次依靠 `versionCode 31` 保证对**同样新包名**的后续升级可覆盖。

---

## 一、需求对照

| 需求 | 实现方式 |
| --- | --- |
| 7×24 小时不间断录音、智能识别人声并丢弃静音/噪声 | `RecordingService` 前台服务 + `START_STICKY` + `PARTIAL_WAKE_LOCK` + 配置持久化自动恢复；`SmartVad` = **Silero VAD 神经网络**（端侧 ONNX 推理）+ 对话段状态机（短促噪声整段丢弃、句间停顿连成一句）；**非人声帧直接跳过编码器，不落盘** |
| 输出格式可选 m4a / mp3 / wav | M4A = `MediaCodec` AAC-LC + `MediaMuxer`；MP3 = 内嵌 **LAME 3.100**（JNI）；WAV = 16-bit PCM |
| 按时长 / 大小自动切割（可双条件） | `splitByDuration` 与 `splitBySize` **两个独立开关，可同时开启**，任一条件先达到上限即切割（OR）；时长基准是**实际写入文件的音频时长**（去掉静音后），大小基准是输出文件字节数，都不是墙钟；WAV 另有 4GB 硬保护 |
| 切割不打断语音 | 每个启用的条件各有软上限 = 硬上限 − 搜索窗口（默认 60 秒）；任一软上限达到后，在第一个**本就要被 VAD 丢弃的无人声片段**处收尾，输出接近且小于先到的那个上限；持续无静音时硬上限兜底 |
| 按起止时刻命名 + 日期文件夹 | `Recordings/yyyyMMdd/yyyyMMdd_HHmm-HHmm.<ext>`，例如 `20261106_1425-1840.m4a`；跨天自动切换目录 |
| 录音自动归档到 IMA 知识库的指定文件夹 | 可选开启：调用 IMA OpenAPI 的 `media_type=15`（录音）+ `folder_id`，分段文件**收尾完成后**自动上传；队列落盘持久化、失败指数退避重试、超限跳过，上传后 IMA 自动转写生成纪要 |

输出文件示例（14:25 开始录音，大量静音被丢弃，墙钟到约 18:40 时实际写入音频接近 60 分钟，在 59 分钟后的一个无人声片段处收尾）：

```
Recordings/
├── 20261105/
│   ├── 20261105_1425-1839.m4a
│   └── 20261105_1839-2253.m4a
└── 20261106/
    ├── 20261106_2310-0000.m4a   ← 跨天时强制收尾，日期前缀用开始日，结束 HHmm 为次日
    └── 20261107/20261107_0000-0414.m4a  ← 新的一天自动切换目录
```

> **起止时间都是墙钟时刻，不是音频时长**：开始 = 该分段起点（会话开始 / 上次切割），结束 = 本次切割或停止时刻。由于静音不写入，一个跨越 4 小时 14 分墙钟的 `20261106_1425-1839.m4a`，文件里只有约 59 分钟音频。
>
> 写入期间先用 `.part` 临时名，编码器 `close()` 完成后才原子重命名为正式名；异常终止残留的 `.part`（缺文件头、无法播放）会在下次启动时清理，最多丢失最后一个分段。同一分钟内出现多个分段时自动追加 `-2`、`-3` 后缀，不覆盖已有文件。

---

## 二、工程结构

```
VadRecorder/
├── settings.gradle / build.gradle / gradle.properties
├── gradlew / gradlew.bat / gradle/wrapper/        # Gradle Wrapper (8.2)
├── app/
│   ├── build.gradle                              # 依赖 onnxruntime-android 1.19.2
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/
│       │   ├── silero_vad.onnx                   # Silero VAD v4 16kHz 单分支，629 KB
│       │   └── silero_vad_LICENSE.txt            # MIT 许可证全文
│       ├── java/com/example/vadrecorder/
│       │   ├── MainActivity.kt          # 主界面：状态 / 实时分贝 / 双时长 / 大录音按钮
│       │   ├── FileListActivity.kt      # 录音文件列表：按日期分组 / 原位播放 / 删除 / IMA 状态
│       │   ├── ShortcutToggleActivity.kt # 桌面快捷方式落点：透明无界面，一键开/关录音
│       │   ├── ShortcutHelper.kt        # 钉「一键录音」快捷方式到桌面（requestPinShortcut）
│       │   ├── SettingsActivity.kt      # 设置页：外观、音频、智能切割、VAD 全部参数、保存位置
│       │   ├── RecorderApp.kt           # Application：恢复外观 + 启动 IMA 上传轮询（20s/轮）
│       │   ├── RecordingService.kt      # 核心：前台录音循环、VAD、dBFS 电平、智能静音点切割、起止时间命名
│       │   ├── RecordingConfig.kt       # 录音参数模型（Serializable）
│       │   ├── RecordingState.kt        # 服务 → 界面状态总线（StateFlow，含 currentDb / 上传状态）
│       │   ├── Prefs.kt                 # 配置 + 外观 + IMA 凭证持久化，服务被杀后恢复
│       │   ├── ima/
│       │   │   ├── ImaConfig.kt        # IMA 上传配置（JSON 持久化，凭证零硬编码）
│       │   │   ├── ImaApi.kt           # IMA OpenAPI + 腾讯云 COS V5 手写签名（零新增依赖）
│       │   │   ├── UploadQueue.kt      # 落盘队列：去重 / 退避重试 / 超限跳过 / 僵尸项清理
│       │   │   ├── ImaUploader.kt      # 编排：网络与电量条件检查、逐项上传、状态回传
│       │   │   └── ImaPicker.kt        # 设置页知识库 / 文件夹选择器（支持逐级下钻）
│       │   ├── audio/
│       │   │   ├── VoiceDetector.kt     # 判定器接口（与状态机解耦，换 VAD 只改实现）
│       │   │   ├── SileroVad.kt         # ONNX Runtime 流式推理 + LSTM 状态回灌
│       │   │   ├── SmartVad.kt          # 对话段状态机（SILENCE/CANDIDATE/SPEECH）+ isSafeSplitPoint
│       │   │   ├── AudioEncoder.kt      # 编码器接口与工厂
│       │   │   ├── WavEncoder.kt / M4aEncoder.kt / Mp3Encoder.kt
│       │   │   └── Lame.kt              # LAME 的 JNI 声明
│       │   └── util/FormatUtil.kt
│       ├── cpp/
│       │   ├── CMakeLists.txt           # 只编译 LAME + JNI 桥接（VAD 已移到 Kotlin 层）
│       │   ├── lame_jni.c               # LAME 的 JNI 桥接层
│       │   └── lame/                    # 内嵌 LAME 3.100 (LGPL)，含 LICENSE
│       └── res/
│           ├── layout/                   # 主界面、设置页、Spinner 深色适配
│           ├── drawable/                 # 矢量图标 + 圆形录音键 + 滑块/电平条形状
│           ├── values/ values-night/     # 语义色与 DayNight 主题（浅色/深色两套）
│           └── xml/                      # 备份规则
└── README.md
```

---

## 三、安装与构建

### 直接安装（无需构建）

1. 取随包附带的 `VadRecorder-v1.15-debug.apk`，传到 Android 8.0+ 手机。
2. 允许「安装未知来源应用」后点击安装；或用电脑执行 `adb install -r VadRecorder-v1.15-debug.apk`。
3. 首次启动授予**录音**与**通知**权限。长时间后台录音请按第七节把应用加入电池优化白名单并锁定后台。
4. 该 APK 使用 Android 调试密钥签名，仅供自用/测试；正式分发请换成自己的签名并修改 `applicationId`。

### 关于 APK 体积（重要）

早期版本只有 6.8 MB，因为它用的是纯 C 的 WebRTC GMM VAD（约 30 KB）。本版引入 Silero 神经网络后：

| 组成 | 大小 | 说明 |
| --- | --- | --- |
| `silero_vad.onnx` 模型 | 0.6 MB | 神经网络本体，其实很小 |
| **ONNX Runtime Mobile** | 主体 | 全功能推理运行时，每个 ABI 的 `libonnxruntime.so` 约 12–17 MB |
| Kotlin / AndroidX / 资源 | ~6 MB | 与旧版相同 |

也就是说，**体积几乎全部来自推理运行时，而不是模型**。为控制体积本工程做了两件事：

- 只打 **arm64-v8a / armeabi-v7a** 两个真机架构（x86 模拟器架构每个要再占约 20 MB）；
- `packaging.jniLibs.useLegacyPackaging = true` 让 `.so` 压缩存放（AGP 默认不压缩、页对齐，会让通用包膨胀到 77 MB），安装时由系统解压，`System.loadLibrary` 行为不变。

因此最终 APK 实测 **19,514,410 字节（19.5 MB / 18.6 MiB）**，仍比「内嵌 Whisper 转写模型」的同类应用（装完几百 MB）小一个数量级。新增的 IMA 上传是零依赖实现，体积几乎没变。若要在 x86 模拟器上运行，编辑 `app/build.gradle` 的 `abiFilters` 加回 `'x86_64', 'x86'` 重新构建即可。

> 若你见到「装完几百 MB」的录音 App，多出来的通常是**语音转文字（Whisper / SenseVoice 等 100–400 MB）、说话人分离、AI 摘要**的模型，与 VAD 无关 —— Silero VAD 模型本身只有 0.6 MB。

### 自行构建前置条件

| 项 | 要求 |
| --- | --- |
| IDE | Android Studio Hedgehog (2023.1.1) 或更新；或命令行 JDK **17** |
| Android SDK | Platform **android-34**、Build-Tools **34.x** |
| **NDK + CMake** | SDK Manager → SDK Tools → 勾选 **NDK (Side by side)** 与 **CMake 3.22.1**。**仅 MP3 编码需要**（VAD 现在是纯 Kotlin + AAR，不再依赖 NDK） |
| 网络 | 首次 Sync 需从 Maven Central 下载 `onnxruntime-android:1.19.2`（约 27 MB AAR） |
| 版本 | compileSdk / targetSdk **34**，minSdk **26**（Android 8.0+） |

### 构建

1. Android Studio → `Open` 选择 `VadRecorder` 目录。
2. 等待 Gradle Sync 拉取 ONNX Runtime 依赖；若提示缺 NDK/CMake，按上表安装。
3. 连接设备（Android 8.0+）→ `Run`。
4. 命令行构建：`./gradlew assembleDebug`，产物在 `app/build/outputs/apk/debug/`。

### 国内网络加速（可选）

- **Gradle 发行版**：编辑 `gradle/wrapper/gradle-wrapper.properties`，把 `distributionUrl` 换成
  `https://mirrors.cloud.tencent.com/gradle/gradle-8.2-bin.zip`
- **依赖仓库**：编辑 `settings.gradle`，放开已注释的阿里云 `maven` 两行（google / public）。

---

## 四、权限

| 权限 | 用途 |
| --- | --- |
| `RECORD_AUDIO` | 录音（运行时申请） |
| `POST_NOTIFICATIONS` | Android 13+ 显示前台服务通知（运行时申请） |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MICROPHONE` | Android 14+ 麦克风类型前台服务 |
| `WAKE_LOCK` | 息屏保持 CPU，避免录音中断 |
| `INTERNET` | 开启 IMA 自动上传时访问 `ima.qq.com` 与腾讯云 COS（全程 HTTPS） |
| `ACCESS_NETWORK_STATE` | 判断当前是否非计费网络，用于「仅 WiFi 上传」策略 |

**不需要**存储权限：文件写在应用专属外部目录，Android 10+ 分区存储下也适用。不开启 IMA 上传时应用不会发起任何网络请求。

---

## 五、使用说明

### 主界面（只保留最常用的信息）

| 元素 | 说明 |
| --- | --- |
| 顶部 | 应用名 + **当前配置摘要**（格式 / 采样率 / 切割 / 「静音点切」标记 / VAD 开关）；右侧两个图标按钮：**外观快捷切换**、**设置** |
| 状态卡片 | 圆点 +「录音中 / 待机」+ 实时判定文字，并附带**模型输出的人声概率**（如「检测到人声对话 · 人声 92%」） |
| **实时输入电平** | 大号 **dBFS** 数字 + 彩色电平条（绿 → 橙 → 红）+「静音 / 轻声 / 正常 / 音量偏大」提示 |
| **录制总时长** | **两个值**：大数字＝从点击「开始录音」起的总墙钟时长（含前面已分割保存的全部分段）；「本段」＝仅当前分片、从它创建算起的墙钟时长 |
| **实际保存时长** | **两个值**：大数字＝全程真正写入文件的音频时长（已去除静音与噪声）；「本段」＝仅当前分片内写入的人声时长 |
| 已丢弃静音 | 两个总计之差与节省百分比，直观看到 VAD 效果 |

> **举例**：已录制 3 小时、其中人声共 2 小时，前面已切出 3 个文件，最后一个文件刚录 10 分钟且其中 5 分钟有人声 → 「录制总时长」显示 `03:00:00`＋`本段 00:10:00`，「实际保存时长」显示 `02:00:00`＋`本段 00:05:00`。「本段」在每次切割收尾后归零重新开始，前面已保存的分段一概不计入。
| **大圆形录音按钮** | 界面视觉中心，带麦克风 / 停止图标，一键开始或停止 |
| 底部文件卡片 | 当前文件名（或上一段已完成的 `yyyyMMdd_HHmm-HHmm` 文件名）、已生成段数、当前文件大小、保存目录，以及 **IMA 上传状态**（待传 / 已完成 / 超限跳过 / 错误原因） |

> **关于 dBFS**：手机麦克风没有绝对声压校准，这里显示的是相对满量程的 `dBFS`（0 为满量程、−60 为底噪下限），用于观察输入电平，**不等于环境声压级 dB SPL**，且**完全不参与人声判定**。计算方式是每 20ms 帧的 RMS → `20·log10(rms / 32768)`，再做「快起慢落」平滑，界面每 150ms 刷新（通知按 1 秒节流）。

### 设置页（点右上角齿轮进入）

所有复杂参数都收在这里，任一改动**即时自动保存**，下次点击「开始录音」时生效：

| 分组 | 可调项 |
| --- | --- |
| 外观 | 主题模式：跟随系统 / 浅色 / 深色 |
| 音频输出 | 文件格式 M4A(AAC) / MP3(LAME) / WAV(PCM)；采样率 8k / 16k / 22.05k / 32k / 44.1k / 48k；码率 32~128 kbps（WAV 忽略） |
| 文件与切割 | **「按时长切割」开关 + 分钟数**（按实际写入音频时长）、**「按大小切割」开关 + MB 数**（按输出文件字节数）；两个开关**可同时开启，任一先到即切**，都关 = 不切割，未启用的数值框自动置灰。另有 **「在无人声片段处智能切割」开关** 与 **「提前寻找静音点」滑块**（5~300 秒，默认 60 秒） |
| **定时开关录音（v1.12，v1.14 精确到秒）** | 多条任务列表，每条可**启用/停用、删除**；「添加定时任务」对话框选**时间（24 小时制，精确到秒）+ 动作（开始 / 切段存文件继续录 / 停止）+ 重复（按周多选 / 仅一次指定日期）**。切段与停止都在最近静音点执行、不切断句子；同秒多任务标红提示、按 **停止 > 切段 > 开始** 取一个；**列表按设定时间升序显示（v1.14.1）**；精确闹钟权限未开启时显示「去开启」；底部显示「下次 HH:mm:ss 自动…」 |
| **时间播报（v1.12）** | 「在人声前自动播报当前时间」开关 + **静音多久后再次播报**（1~180 分钟，默认 10）。内置离线中文语音，无需联网或系统 TTS |
| 人声检测 | 开关、**判定阈值 0.30~0.80**（默认 0.50）、**四个滑块**（阈值 / 最短对话段 0~1000ms / 句间停顿·字尾保留 0~1500ms / 字头补录 0~500ms）、息屏保活 |
| IMA 知识库自动上传 | 启用开关、Client ID / API Key、**选择知识库**（自动拉取列表）、**选择文件夹**（支持逐级下钻）、可直接粘贴 ID、测试连接、仅 WiFi、仅充电、超限跳过、上传后删除本地文件、**立即同步** |

阈值是模型输出概率的门槛：**调低更灵敏**（不易漏轻声/远场，但可能把噪声当人声），**调高更严格**（嘈杂环境更干净，但可能漏字）。默认值：阈值 0.50、最短对话段 120ms、字尾 400ms、字头 150ms、保活开。推荐采样率保持 **16 kHz**，判定最准确。

**双条件切割**：两个开关彼此独立，判定是「或」。例如同时设 60 分钟 + 100 MB：压缩格式 60 分钟只约 27 MB，时长先到，约 59 分钟就切；若设 600 分钟 + 100 MB，则约 99.5 MB 时大小先到；WAV 16 kHz 下 100 MB 只够约 55 分钟，会由大小先触发。两个上限只需守住一个，谁先到谁决定切割时机。

**智能切割怎么工作**：设上限 60 分钟、窗口 60 秒时，第 59 分钟开始「待切割」；此后遇到的第一个本来就要被 VAD 丢弃的无人声片段，就在那里收尾，因此输出音频接近且小于 60 分钟，且不会把一句话切成两半。双条件时每个条件各自折算自己的软上限（大小条件按码率 / 采样率把窗口秒数折算成字节），谁先进入软限谁先开始找静音点。窗口越大越容易等到自然停顿，但输出会略短于上限；调小窗口则更贴近上限。关闭 VAD、关闭该开关，或两个切割条件都关时，智能切割控件自动置灰。

> **VAD 判定不依赖音量**：Silero 是 LSTM 神经网络，直接输出人声概率。风扇、空调、键盘、纯音、音乐即使很响也会被判为非人声；界面上的 dBFS 只用于观察输入电平。

### IMA 知识库自动上传（可选，默认关闭）

IMA（ima.copilot）提供官方 OpenAPI，其中 `media_type=15` 就是**「录音」类型**，支持 mp3 / m4a / wav / aac，且 `add_knowledge` 可传 `folder_id` 落到**指定知识库的指定文件夹**。上传后 IMA 会自动转写音频并生成原文、速览与纪要。

#### 接入步骤

1. 浏览器打开 **https://ima.qq.com/agent-interface** 登录，生成 **API Key** 并记下 **Client ID**。API Key **只显示一次**，丢失只能撤销重建。
2. App → 右上角设置 → 最下方「IMA 知识库自动上传」，填入 Client ID 与 API Key。
3. 点「测试连接」确认凭证可用；点「选择知识库」从列表里选目标知识库，点「选择文件夹」逐级进入子文件夹并选为目标（文件夹 ID 留空 = 根目录）。两个 ID 也支持直接粘贴。
4. 打开「启用自动上传」。此后每个分段文件收尾完成即自动入队上传。设置页「立即同步」会忽略 WiFi / 充电限制立刻补传，并重新激活之前跳过或放弃的项目。

> **「选择文件夹」为什么现在能列出文件夹**：`get_knowledge_list` 把文件夹当作 `media_type=99` 的特殊知识条目，与普通文件混在 `knowledge_list` 里，ID 在 `media_id`（通常带 `folder_` 前缀）、名称在 `title`；另一些版本用 `FolderInfo`（`folder_id` + `name`）或单独放在 `folder_list`。客户端把这些形态全部兼容、合并多个候选数组并按 ID 去重，逐级下钻时把选中的 ID 原样作为 `folder_id` 传回。若某层级仍未列出子文件夹，可在设置页直接粘贴文件夹 ID。

> 这是**纯 HTTP API Key 调用**，不是账号登录 / 授权连接，也不需要 WorkBuddy 的 IMA 连接。凭证以 JSON 存在本机 SharedPreferences，不写入代码、不随 APK 分发、不传第三方；所有请求走 HTTPS。

#### 默认策略（都可在设置页改）

| 项 | 默认 | 说明 |
| --- | --- | --- |
| 触发时机 | 分段 `close()` + 重命名完成后 | 只上传完整文件；**额外双重保险**：上传前 `ImaUploader.isInProgressRecording()` 会拦截任何仍在录制的文件（`.part` 容器、`.parts` 分片目录、隐藏临时目录），绝不会传半个文件 |
| 扫描间隔 | 20 秒 | `RecorderApp` 在进程存活期间持续轮询；**停止录音后仍会继续补传** |
| 网络 | 仅 WiFi / 非计费网络 | 关闭后移动数据也可上传（7×24 场景注意流量与耗电） |
| 充电 | 不限制 | 可勾选「仅充电时上传」，但很多手机长期不充电会一直不传 |
| 超限 | 自动跳过并提示 | IMA 限制单文件 100 MB、时长 2 小时 |
| 本地文件 | 永远保留 | 可勾选上传成功后删除，默认关闭以避免网络问题丢数据 |
| 失败 | 指数退避重试 | 60s → 120s → 240s … 上限 30 分钟，最多 24 次；「立即同步」可重新激活 |

#### 上传链路

```
分段文件收尾 → UploadQueue 入队（落盘 JSON + 文件指纹去重）
      ↓ 每 20 秒 / 手动同步
create_media(file_name, file_size, content_type, knowledge_base_id, file_ext)
      → 返回 media_id + COS 临时凭证(secret_id / secret_key / token / cos_key / ...)
      ↓
COS PUT：COS V5 签名（HMAC-SHA1，手写，零 SDK 依赖）+ x-cos-security-token
      ↓
add_knowledge(media_type=15, media_id, title=file_name,
              knowledge_base_id, folder_id, file_info{cos_key, file_size, ...})
      → 成功出队；失败退避重试
```

**零新增依赖**：HTTP 用 Android 自带 `HttpURLConnection`，JSON 用 `org.json`，COS V5 签名用 `javax.crypto.Mac` 手写（已与腾讯云官方 Node 签名示例逐字节比对一致）。因此 APK 体积仍是 19 MB，也不会引入需要联网拉取的新依赖。

#### IMA 侧限制（务必看）

| 限制 | 值 | 对本 App 的影响 |
| --- | --- | --- |
| 音频格式 | mp3 / m4a / wav / aac | 与本 App 三种输出完全对应 |
| 单文件大小 | 100 MB | **WAV 会超**：16 kHz/16bit 录 60 分钟约 110 MiB，44.1 kHz 约 303 MiB；M4A/MP3 64 kbps 录 60 分钟约 27.5 MiB，没问题 |
| 单文件时长 | 2 小时 | 切割时长设 >120 分钟时，即使压缩格式也会被跳过；这里指**实际写入的音频时长**，不是墙钟 |
| 同名检查 | `check_repeated_names` 不支持 `media_type=15` | 靠 `yyyyMMdd_HHmm-HHmm` 命名天然不重名；队列另有文件指纹去重 |

超限文件**仍完整保留在手机本地**，只是不上传，界面会显示跳过数量与原因。需要全部上传请改用 M4A/MP3，或把切割时长调到 ≤ 60 分钟（WAV 建议 ≤ 45 分钟且 16 kHz）。

> **未端到端验证**：沙箱没有你的 API Key，也没有 Android 真机，IMA 接口实际响应结构、COS 上传签名是否被接受、IMA 对音频的转写都需你在真机上用「测试连接」+「立即同步」确认。代码已对 `data` 嵌套 / 平铺两种响应、凭证字段别名、COS 自定义域名做了兼容，但 IMA OpenAPI 若调整字段仍可能需要适配。

### 深色模式

`Theme.MaterialComponents.DayNight` + `values-night/` 两套语义色。默认**跟随系统**；也可在设置页固定，或点主界面右上角图标循环切换，重启后保持。

**保存位置（支持自定义）**

默认写在应用专属外部目录：

```
/storage/emulated/0/Android/data/com.example.vadrecorder/files/Recordings/<yyyyMMdd>/
```

- **改到自定义位置**：设置页 → 「文件保存位置」→ 点「选择文件夹」调起系统 SAF 目录选择器，选任意可读写目录（如 SD 卡、OTG U 盘、Documents）。选中后所有新录音最终只保存在该目录下的 `<选中目录>/<yyyyMMdd>/` 层级（**直接按日期建子文件夹，不再套 `Recordings/`**），**IMA 上传也按「每日一个文件夹」的结构**。选择的 tree Uri 用 `takePersistableUriPermission` 持久化，重启 / 划掉 App 后依然有效；选择记录在本地。
- **设置后不再双份占用空间**：录音编码阶段仍需在应用专属目录写临时文件（WAV 头回填、M4A 分片合并都要求可随机读写的本地文件），但**每个分段完成后会复制到自定义位置并立即删除本地副本**，所以稳定状态下文件**只存在于设置的位置**，不会出现「默认目录 + 自定义目录各一份」的双倍占用。若某次复制失败（如权限被收回），会保留本地副本兜底，绝不丢数据；logcat 会有 `自定义位置：` 报错。
- 自定义位置下的文件同样支持**播放、分享、重命名、删除、IMA「立即同步」**——上传时会先把 SAF 内容拷到缓存临时文件，再复用本地文件的上传链路（IMA 侧标题仍是原始文件名）。
- 取文件：Android Studio 的 **Device Explorer**、设备文件管理器，或

  ```bash
  adb pull /sdcard/Android/data/com.example.vadrecorder/files/Recordings ./Recordings
  ```

> 应用专属目录在**卸载应用时会被系统删除**，自定义位置不会随 App 卸载被清掉。需要长期归档请导出到自定义位置或另行备份。

### 录音文件列表与播放

主界面顶栏右侧有**文件夹图标**按钮，点开进入「录音文件」界面，集中管理已录文件。

**顶栏两个按钮**：

| 按钮 | 作用 |
| --- | --- |
| **文件夹图标** | **打开录音所在目录**：若设置了自定义保存位置，直接用系统文件管理器打开该目录；否则给出应用私有目录的绝对路径（可一键复制），并提供「打开最新录音」 |
| **刷新图标** | 重新扫描目录（含自定义位置的镜像副本），并弹出「已刷新 · 共 N 个文件」提示 |

| 功能 | 说明 |
| --- | --- |
| **按日期分组** | 同一天（`yyyyMMdd/`）的文件归在一个日期分组头下，向下按时间排列；已配置自定义位置时，列表展示该位置的文件（本地默认目录只作录音过程临时区） |
| **紧凑列表** | 每行横向排布「**对号占位** | 文件名+大小·时长 | 云同步 | 播放」，四个元素垂直居中；对号、云同步、播放为 32dp 等大图标。对号位置**始终预留**（不显示时隐藏但占位），选中不再挤动文件名；选中卡片有**主色描边高亮** |
| **原位播放 / 暂停** | 点每项的播放钮用 `MediaPlayer` 就地播放，按钮变暂停；同一时间只播一个，切到别的项自动停上一个 |
| **进度条 + 时长** | 活跃项显示实时进度条与「已播 / 总时长」（总时长由文件名 `yyyyMMdd_HHmm-HHmm` 推算，跨午夜自动 +24h）；非活跃项只显示总时长 |
| **IMA 同步（红/绿云朵）** | 每行右侧有一个**云朵图标**：**红色**＝未同步，点击即用当前凭证上传该文件（忽略 WiFi / 充电限制，但仍遵守体积上限），同步期间显示**转圈进度**；**绿色**＝已同步，**再点一下可「从 IMA 云端删除」**（确认后删除云端副本、本地不变，验证删除生效后回到红色可重新同步；若 IMA 删除接口未生效会提示到 IMA 客户端手动删除）。**本地文件与自定义位置(SAF)文件都支持**（SAF 文件上传时先把内容拷到缓存临时文件，复用同一上传链路，IMA 侧标题仍是原始文件名） |
| **删除** | 删除带二次确认，删除的是文件本身（IMA 侧已上传的副本不受影响）；入口在长按菜单 |
| **长按 = 多选 + 菜单** | 长按某项进入**多选模式**，并在**手指按下的位置**就近弹出菜单（**淡入上浮动画**）：**重命名 / 分享 / 删除 / 取消选择**（宽度贴合文字、带描边；图标与字体同色）；多选模式下单击可勾选 / 取消，**摘要行追加显示「已选中 N 个」**（列表不位移）；菜单的分享/删除作用于**全部选中项**（标题带数量），可一次性批量分享或删除 |
| **分享** | 通过系统分享面板把文件（本地走 FileProvider、自定义目录走 SAF Uri）以 `audio/*` 发给其它 App，支持多选 `ACTION_SEND_MULTIPLE` |

打开该界面时会**先执行一次崩溃恢复**（`PartRecovery.recover()`），把上次异常退出残留的 `.part` 临时文件即时修复为可播放文件后再列出，所以即使上次是被强制中断的录音，也能在这里直接播放。

### 定时开关录音（v1.12，v1.14 精确到秒 / 新增切段）

设置页 → 「定时开关录音」→「添加定时任务」。可添加多条，每条是一个**独立动作**：

| 字段 | 说明 |
| --- | --- |
| 时间 | 24 小时制，**精确到秒**（如 `08:00:00` / `18:30:45`；TimePicker 选时分、下方 NumberPicker 选秒） |
| 动作 | **开始录音** / **切段存文件（继续录）** / **停止录音（静音点）**，一条任务只做一件事 |
| 重复 | **按周重复**（周几多选，可全选＝每天）或 **仅一次**（点按钮选具体日期） |

行为约定：

- **静音点执行**：「切段」与「停止」都不在句子中间动手 —— 到点后等 VAD 确认静音（与智能切割同一安全点判据）才封口 / 收尾，不切断正在说的话。一直说话等不到静音点时，「停止」最多等 **20 秒**强制收尾；VAD 关闭（全量录制）时无句子概念，任意帧即安全点。
- **切段不中断录音**：`SPLIT` 只让录音线程封口上一段、下一个人声帧开新文件，麦克风 / VAD / 编码器全程不重建，因此不存在「停止 + 下一秒开始」的收尾竞态（旧 `finish()` 清掉新录音状态）。
- **幂等**：到点先看**当前真实录音状态**（用落盘心跳 `Prefs.isAlive()`，不是内存状态），**已经是目标状态就什么也不做** —— 例如已停止时收到「停止」、正在录时收到「开始」、没在录时收到「切段 / 停止」，都是完全静默跳过，不启停、不写日志、不弹提示。
- **冲突**：同一秒有多条任务时，设置页**标红提示**，执行时按「**停止 > 切段 > 开始**」取优先级最高的一个；同刻 STOP+SPLIT 时先切段再停，两段数据都不丢。
- **错过**：关机 / 进程不在期间错过的任务**一律跳过、不补执行**；开机后只重建未来的闹钟；Doze 造成的几分钟延迟仍会执行。
- **链式闹钟**：系统里始终只挂「下一次最近任务」**一个**精确闹钟，执行后自动重挂下一个；开机 / 升级 / 时间时区变化 / App 启动 / 任务增删改 / 服务启停都会兜底重算，防止链断。
- **通知提示**：录音时常驻通知**展开**会显示「下次 08:00:30 自动开始 / 切段 / 停止」（精确到秒，折叠态信息仍保持精简）。
- **权限**：需要系统「闹钟和提醒」（精确闹钟）权限。若被关闭，设置页会显示红色提示与「去开启」按钮；不开启也能用，但会降级为**不精确闹钟**，触发可能延迟数分钟。部分国产 ROM 还需在系统设置里允许自启动 / 锁定后台。

> Android 14 限制说明：定时「开始」时 App 通常在后台甚至进程已死，普通方式启动录音前台服务会被系统拒绝。本实现用 `PendingIntent.getForegroundService()` 把闹钟交给系统 `AlarmManager`、由**系统组件**代为拉起服务，官方两层豁免（精确闹钟豁免后台启动 + 系统组件启动豁免「使用中」麦克风权限）都合法命中；详见第六节。

### 时间播报（v1.12）

设置页 → 「时间播报」，打开开关并设定「静音多久后再次播报」（**1~180 分钟，默认 10**）。

- **何时播**：本次录音**第一次真正有声音要落盘**时（开头一直静音就一直不播）；之后每当**连续无写入**达到设定时长，**下一次**有人声落盘时再播一次。
- **播什么**：「现在 X 点 Y 分」，24 小时制、不带日期、不带上午下午，时间取**插入瞬间**的系统时间。例：`现在 14 点 32 分`、`现在 14 点整`。
- **怎么播**：语音**写进录音文件**，紧贴在下一段人声之前（音频流＝「播报 → 人声」连续）。**不外放**、不会被麦克风二次录入、不打断被录的人、不丢任何人声；**不会生成只含播报的文件，也不会在纯静音期凭空出声**。
- **音色/音量**：内置离线中文片段（无联网、无需系统 TTS 引擎），采样率自动匹配当前录音设置，播报前后各 200ms 静音、音量比人声低约 6dB。一次约 2~4 秒。
- **统计**：播报如实计入「实际保存 / 本段 / 总计」时长与按时长切割（文件里确实有这段声音）；刚写入的几帧不触发切割，避免播报被切成两半。**VAD 关闭**时全量录制没有静音，只在第一次落盘播报一次。

### 桌面快捷方式（一键开始 / 停止录音）

可以把「一键录音」快捷方式钉到桌面，**不用打开 App 就能开/关录音**：

| 步骤 | 说明 |
| --- | --- |
| **添加** | 设置页 → 「桌面快捷方式」→ 「添加到桌面」；或在主界面**长按大录音按钮** |
| **开始** | 点桌面快捷方式 → 立即按当前设置开始录音（Toast 提示「已开始录音」），全程不显示 App 界面 |
| **停止** | 再点一次 → 立即停止并收尾当前分段（Toast 提示「已停止录音」） |

实现上快捷方式指向一个**透明中转 Activity**（`ShortcutToggleActivity`）：进来判断 `RecordingState`，没在录就 `startForegroundService(ACTION_START)`，正在录就发 `ACTION_STOP`，随即退出。未授予麦克风权限时自动跳主界面引导授权。快捷方式用 `ShortcutManager.requestPinShortcut`（Android 8.0+ 全覆盖）创建，图标为红底白色麦克风，标签「一键录音」。

### 快捷设置磁贴（下拉控制栏一键开 / 关）

不想在桌面放图标，还可以把开关放进系统的下拉控制栏：

| 步骤 | 说明 |
| --- | --- |
| **添加** | 下拉通知栏到底 → 点「编辑 / 铅笔」→ 在可用磁贴里找到 **VAD 录音** → 拖到上方已启用磁贴 → 完成（Android 7.0+，本应用 minSdk 26 全覆盖） |
| **开始** | 点一下磁贴 → 立即按当前设置开始录音，磁贴高亮、标签变「停止录音」 |
| **停止** | 再点一下 → 立即停止并收尾当前分段，磁贴恢复「开始录音」 |

实现为 `RecordTileService`（`TileService`）：点击时经 `startActivityAndCollapse` 唤起上面的透明中转 Activity 完成开关。刻意由**前台 Activity** 去 `startForegroundService`，是因为 Android 12(API 31)+ 已禁止从后台直接启动前台服务，直接从 `TileService` 发起可能被系统拒绝。磁贴图标（`ic_qs_tile_record.xml`）与常驻通知的 smallIcon 共用同一枚麦克风图标 —— 状态栏图标本身即表达「正在录音」，所以通知文案不再重复写「录制中」。

**亮灭判定（v1.11）**：磁贴的 `state/icon/label` 缓存在 **SystemUI 进程**，App 进程被强杀不会自动复位，所以**不能只读内存 `RecordingState`**（否则会留下假开启）。现在以 `Prefs.isAlive()` 的**落盘心跳**为准：录音循环每 5 秒写一次时间戳，进程一死心跳停止，超过 15 秒即判定僵死；`onStartListening` / `onTileAdded` 按此重绘，面板可见期间每秒重判一次，即使 `requestUpdate()` 没送达也会自动熄灭。录音中仍订阅内存 StateFlow 保证启停跟手。录音中实心点亮、待机空心熄灭（`ic_qs_tile_idle`），叠加系统高亮着色。

---

## 六、实现原理

```
AudioRecord(16-bit PCM, 20ms/帧 = 320 样本)
        │
        ├─ 仅当用户选了其它采样率时，线性重采样到 16 kHz
        ▼
SileroVad：累积到 512 样本(32ms) → ONNX Runtime 推理
        输入 x[1,512] + LSTM 状态 h/c[2,1,64]
        输出 prob = P(人声) + 新状态（必须回灌）
        │  推理固定单线程；每个 OnnxTensor / Result 显式 close()
        ▼
SmartVad 对话段状态机（阈值可调，默认 0.50）
   SILENCE   : 维护 pre-roll 环形缓冲，丢弃全部帧 ← 唯一允许的安全切割点
   CANDIDATE : 累积语音帧；够「最短对话段」才确认，否则整段丢弃（滤掉突发噪声）
   SPEECH    : 逐帧写入；静音在 hangover 内仍写入（句间停顿不断开）
        │  返回「本次应写入的帧列表」，空列表 = 直接丢弃、不调用 encoder
        ▼
AudioEncoder.write(pcm)   → WavEncoder / M4aEncoder / Mp3Encoder
        │  累加 fileWrittenSamples（本段实际写入音频时长）
        ▼
切割判定：时长/大小两条件各自算软·硬上限，任一达到即 armed（OR）
        → 等待 SILENCE 连续 3 帧 → encoder.close()
        任一硬上限 / 跨天 / WAV 4GB → 强制兜底
        │  close() 后把 .part 临时文件重命名为正式名
        ▼
Recordings/yyyyMMdd/yyyyMMdd_HHmm-HHmm.<ext>
        │
        └─(可选) IMA 队列 → create_media → COS PUT(COS V5 签名)
                  → add_knowledge(media_type=15, folder_id) → 成功出队 / 失败退避
```

**人声检测**：`SileroVad.kt` 用 `OrtEnvironment.createSession(byte[], SessionOptions)` 从 `assets` 加载 629 KB 的 ONNX 模型，每次把 512 个归一化样本和 LSTM 状态喂给 `session.run()`，取 `prob` 并把 `new_h/new_c` 原地写回状态数组。调用方按 20ms 帧驱动，内部累积到 512 样本才推理一次，因此判定延迟最多约 32 ms。全程端侧、单线程、无网络请求。

**为什么要状态机**：概率逐帧跳动，一次咳嗽或敲击也可能越过阈值。状态机要求连续累积到「最短对话段」才确认写入，句中短停顿由 hangover 连回同句，确认时一次性补回 pre-roll 字头。这样静音帧**从未进入编码器**，是真正的边录边丢，不是录完再剪。

**智能切割**：切割基准是当前文件**已写入的音频时长**（`fileWrittenSamples / sampleRate`），而不是墙钟 —— 因为静音被丢弃，60 分钟音频可能跨越几个小时墙钟。`SmartVad.isSafeSplitPoint` 只在状态机处于 `SILENCE`（本帧无人声、前面没有未确认候选段、也没有正在收尾的对话段）时为 true；`RecordingService` 连续确认 3 帧（60ms）才把它当作「一个要被抛弃的无人声片段」。软上限（硬上限 − 搜索窗口）之后遇到该片段就 `encoder.close()` 并重命名，**切割点永远落在静音处，不会把一句话切到两个文件里**，输出时长接近且小于设定上限。若持续说话始终没有静音，硬上限处强制兜底（唯一可能切在词中间的情况）；跨天与 WAV 4GB 保护也走硬兜底。按大小切割时，同一个「提前窗口」按格式码率折算成字节数，逻辑一致。

**命名与落盘**：文件名在打开文件时还不知道结束时间，因此先写 `yyyyMMdd_HHmm-REC-N.<ext>.part`，等编码器 `close()` 完成（WAV 回填头、MP3 flush、M4A remux 成标准 MP4）后，才用分段起止墙钟时刻重命名为 `yyyyMMdd_HHmm-HHmm.<ext>`。目录按分段开始日创建，跨天自动切换。

**崩溃安全（强制中断不丢数据）**：录音过程中若被强杀、划掉 App 或系统低内存回收，已写入的数据不会丢失。`PartRecovery.recover()` 在 **App 启动时**与**打开「录音文件」列表时**都会执行，把残留的临时文件修复成可播放成品：

- **WAV / MP3**：流式容器，写一段就是一段，残留尾部直接补齐为正常文件即可播放；
- **M4A（ADTS AAC 流式封装）**：这是上一版「强退后文件打不开」的根因——MP4 的 `moov` 只在 `stop()` 时写，没 `stop()` 的文件永远打不开。现改为每帧自带 7 字节帧头的 **ADTS AAC**（无 `moov` 依赖），截断后仍能逐帧播放（最多丢最后一帧 ~23ms）；录制过程中按 checkpoint 固化成一个个 ADTS 分片（`.aac`），`PartRecovery` 把它们 **remux 合并**成单个标准 MP4 `.m4a`。即使只剩最后一个被截断的分片，也能合并出可播放文件，**绝不再产出「能生成但打不开」的损坏文件**；
- 修复后正常进入按日期分组的文件列表，可直接播放查看。

> 早期版本把缺 `moov` 的 `.part` 直接丢弃（最多丢最后一个分段），或把空容器重命名成 0 字节损坏文件。现统一改为 **ADTS 流式封装 + remux 合并**，已录制的数据几乎零丢失，且恢复出的都是标准可播放文件。

**界面与状态回传**：服务通过同进程 `StateFlow` 单向推送状态。除文件名、大小、段数、两个时长外，还包含 `currentDb`、人声概率与 `lastFileName`（切割完成后的正式文件名，静音间隙回显「上一段」）。「实际保存时长」由 `totalWrittenSamples / sampleRate` 得出，与墙钟时长相减即为已丢弃静音。

**7×24 保活**：前台服务（`foregroundServiceType="microphone"`）+ 常驻通知 + `START_STICKY`；配置与「正在录音」意图标记写入 SharedPreferences，服务被系统回收 / 崩溃后拉起时按持久化配置**自动续录**。`RecordingService` 显式 `stopWithTask="false"`，用户划掉任务时仍能收到 `onTaskRemoved` 做同步收尾。通知刷新始终走 `startForeground()`（保持 `FLAG_FOREGROUND_SERVICE`，避免服务降级被回收、也避免进程死后留下僵尸通知）；`START_STICKY` 恢复分支刻意不按心跳判死，空服务实例（`ACTION_SET_VAD_MODE` 到达但未在录音）会立即自我结束。首次开始录音时会**一次性引导**把应用加入电池优化白名单（跳系统设置列表页，不申请敏感权限），这是用户侧最有效的防后台查杀手段；部分国产 ROM 还需在系统设置里额外「锁定后台 / 允许后台运行」。

**进程意外结束时的状态自洽（v1.11）**：录音循环每 5 秒向 SharedPreferences 写一次**活性心跳**，进程一死心跳即停，超过 15 秒判定为僵死。`RecordTileService` 按 `Prefs.isAlive()` 判定亮灭，`RecorderApp` 则在进程启动第一时间清掉历史残留通知并请求磁贴按该判定重绘，两者都不再依赖随进程消失的内存状态；`settleUiState()` 在划掉任务 / `onDestroy` / 正常停止时同步写盘「已停止」并清通知、刷磁贴。因此「崩溃、被系统杀、手动划掉」三种情况下，通知与磁贴都会回到「未在录音」，不会出现假开启。

**定时开关录音（v1.12）**：任务表用**独立 JSON**（`ScheduleStore`，与 `RecordingConfig` 的 Serializable 完全解耦，避免旧存档反序列化拿到 JVM 默认值）。`ScheduleManager` 每次只算「所有启用任务里最近的下一次触发」，用 `AlarmManager.setAlarmClock()` 挂**唯一一个**精确闹钟，目标是 `PendingIntent.getForegroundService()` 指向 `RecordingService.ACTION_SCHEDULED`。到点由系统组件拉起服务，`onAlarmFired()` 用 `Prefs.isAlive()` 做幂等判断（已是目标状态→NOOP 完全静默）、同刻冲突按「停止优先」，随后链式重挂下一个。`ScheduleReceiver` 在开机/升级/时间时区/权限变化时只**重算闹钟，绝不启动录音 FGS**（Android 14 禁止 BOOT_COMPLETED 接收器启动 microphone FGS）。常驻通知的「下次 HH:mm」由 `ScheduleStore.nextHint()` 实时计算并纳入去重键。

> **两层平台豁免（为什么闹钟直连服务）**：Android 12 禁止后台启动 FGS，豁免之一是「应用调用精确闹钟完成用户请求的操作」；但 targetSdk 34 时 Android 14 对 microphone 这类**「使用中」权限**还有第二层限制——创建服务时若 App 不在前台会抛 `SecurityException`，其豁免清单包含「**系统组件启动服务**」。`getForegroundService` PendingIntent 由 `AlarmManager`（系统组件）代为发送，两层都命中；若改成 BroadcastReceiver 里自己 `startForegroundService()` 则不属于「系统组件启动」，定时「开始」会静默失效。闹钟拉起的服务被平台要求「5 秒内 startForeground()」，因此空实例（NOOP / STOP 时已停 / START 失败）先补一次 `startForeground()` 再同步移除退出，用户无感且不留僵尸通知。用户关闭「闹钟和提醒」权限时 `canScheduleExactAlarms()` 检测后降级 `setAndAllowWhileIdle`（Doze 下延迟数分钟仍执行）。

**时间播报（v1.12）**：语音是 `assets/tts/` 下 15 个 16kHz/16bit 单声道裸 PCM 片段（edge-tts 预生成、ffmpeg 转码，共约 170KB）。`TimeAnnouncer` 按「现在 + 小时读法 + 点 + 分钟读法」查表拼装，前后各 200ms 静音、片段间 60ms、整体 ×0.5 增益（约 −6dB），再线性插值重采样到当前录音采样率；按目标采样率缓存片段，`startRecording()` 时主线程 `preload()` 预热，**URGENT_AUDIO 录音线程只做纯内存拼接、绝不读磁盘**。插入点是 `recordLoop()` 里 `framesToWrite.isNotEmpty()` 分支、`openNewFile()` 之后写人声帧之前：先 `encoder.write(播报PCM)` 再写人声，音频流连续。触发 A = 本次录音首次落盘（`!announcedOnce`），触发 B = 连续无写入达阈值后再次落盘；静音计时用独立单调时钟 `lastWriteRealtime`（只在真正写入时刷新，静音期停住），**刻意不复用会被切割归零的 `silentRun`**。播报如实计入 `fileWrittenSamples/totalWrittenSamples`，并用 `announceGuardUntil` 让刚写入的几帧不触发切割。资源配置走独立 `AnnounceSettings` JSON，与 Serializable 解耦。

**MP3 编码**：LAME 源码内嵌在 `cpp/lame/`。`CMakeLists.txt` 刻意**不定义** `HAVE_CONFIG_H` / `HAVE_NASM` / `HAVE_XMMINTRIN_H`，绕开 autotools 配置走纯 C 标量实现；`ieee754_float32_t` 通过编译定义映射到 `float`。

---

## 七、重要说明与已知限制（请务必阅读）

1. **「零静音」的精确含义**：为不吞字，默认会写入极少量非语音音频（字头补录 150ms、句间停顿/字尾保留 400ms、对话确认前候选缓冲里最多 160ms 的短停顿，以及 AAC/MP3 编码器 `close()` 时末帧补零约 20~70ms）。若要求**严格只有概率越过阈值的帧才写入**，把「字头补录」「句间停顿 / 字尾保留」「最短对话段」都设为 **0**；此时 WAV 完全精确，M4A/MP3 仍可能有末帧编码补零。
2. **切割按「实际写入音频时长 / 输出文件字节数」判定，文件名里的起止时间是墙钟时刻**，两者不是一回事。静音被丢弃后，界面上「实际保存时长 < 录制总时长」是 VAD 生效的证据；一个 `20261106_1425-1839.m4a` 覆盖 4 小时 14 分墙钟，但文件里只有约 59 分钟音频。
3. **智能切割保证正常情况不切断语音**，只有「持续说话、从软上限到硬上限都不出现静音」时才会硬兜底切割（此时可能落在词中间）。关闭 VAD 或关闭智能切割开关时退化为到点即切；跨天为遵守日期目录规则也会强制切割。双条件同时启用时两个上限取「或」，先到的那个决定何时进入软限；大小上限按输出文件实时字节数判定，压缩格式受码率影响、WAV 受采样率影响。
4. **WAV 单文件上限 4GB**（RIFF size 为 32 位无符号）。代码里在 3.9GB 处强制切割。
5. **7×24 的现实约束**：Android 及部分厂商的省电策略仍可能杀死后台服务。请把应用加入**电池优化白名单**、锁定最近任务、允许后台运行；`START_STICKY` + WakeLock 能自动恢复，但无法 100% 保证不被杀。长时间插电更稳妥。
6. **应用专属目录在卸载时会被删除**，且部分文件管理器默认不显示 `Android/data`。需要公共目录时改用 `MediaStore.Audio.Media` 或 SAF。
7. **采样率与码率**：固定单声道 16-bit。非 16 kHz 输入会重采样到 16 kHz 供判定，编码器仍用原始采样率，**推荐保持 16 kHz**。
8. **不想装 NDK**：删除 `externalNativeBuild {}` 只会让 **MP3 编码失效**（VAD 已不依赖 NDK，Silero 仍可正常工作），但必须从 `OutputFormat` 移除 `MP3`。
9. **VAD 的能力边界**：它区分「人声」与「静音/噪声」，**不区分说话人**，也无法判断声音是否来自现场真人 —— 电视/广播里的人声、歌曲中的人声同样会被判为语音录进去。极轻或远场语音可能漏检，把阈值调低即可。本项目**不做语音转文字、说话人分离、AI 摘要**；这些能力需要 Whisper / SenseVoice 等百 MB 级模型。
10. **架构覆盖**：预编译 APK 只含 arm64-v8a / armeabi-v7a。x86 模拟器需按第三节改 `abiFilters` 重新构建。
11. **模型/运行时加载失败时**会降级为「全量录制」并在界面提示，不会让录音线程崩溃；此时没有 VAD 静音信息，智能切割自动退化为到点即切。
12. **跨天分段的日期前缀用「开始日」**，结束 HHmm 可能是次日（如 `20261106_2310-0000.m4a`），文件仍归在 `20261106/` 目录；下一段才进入 `20261107/`。
13. **IMA 上传不是同步备份**：默认仅 WiFi、20 秒扫描、失败退避，因此文件落盘到出现在知识库之间可能有分钟级延迟；离线期间会排队。默认**不删除本地文件**，卸载 App 会连本地录音一起删除，重要内容请另行归档。
14. **WAV 基本传不上去**：受 IMA 单文件 100 MB 限制，16 kHz WAV 录 60 分钟约 110 MiB、44.1 kHz 约 303 MiB，都会被「超限跳过」。要自动上传请用 M4A / MP3，或缩短切割时长。切割时长 > 120 分钟时压缩格式也会撞 IMA 的 2 小时时长限制。
15. **IMA OpenAPI 属于开放接口而非稳定 SDK**：`create_media` 返回的 COS 凭证字段、COS 自定义域名、响应是平铺还是包在 `data` 里都可能变化，代码已做兼容但未在真机验证。API Key 泄露等同于他人可往你的知识库写内容，请勿把填好凭证的手机或配置文件交给他人。
16. **定时任务依赖系统精确闹钟与后台权限**：到点能否准时，取决于系统「闹钟和提醒」权限、电池优化白名单与厂商 ROM 的自启动/后台锁定策略。关掉精确闹钟权限会降级为不精确闹钟（可能延迟数分钟）；部分国产 ROM 在息屏/黑屏下对 `setAlarmClock` 也有额外管控。定时「开始」是**系统组件拉起服务**，若系统本身回收了麦克风权限或 ROM 强行拦截，仍可能失败 —— 建议配合电池优化白名单使用，并实机验证一次「设 2 分钟后自动开始」。
17. **时间播报会改变录音内容**：播报音频真实写入文件（默认约 2~4 秒/次），因此计入「实际保存时长」与按时长切割，也会被 IMA 转写进纪要；不需要时关掉开关即可。播报的「静音」指「无有效人声写入」，音乐/噪声同样算静音；VAD 关闭时全量录制无静音，只在首次落盘播一次。离线语音为固定女声中文片段，音色不可调。

---

## 八、本仓库已做的验证

已在沙箱内安装完整 Android SDK（Platform 34 / Build-Tools 34.0.0 / NDK r25b / CMake 3.22.1）并执行**完整 Gradle 构建**，产出可安装 APK。

### 智能切割与命名（逻辑仿真）

用 Python 逐帧（20ms）复刻 `RecordingService` 的切割决策，硬上限 60 分钟、窗口 60 秒、连续 3 帧静音确认；模拟「每 20 秒约 4.63 秒人声」的稀疏对话（≈23% 人声占比），从 2026-11-06 14:25 起录：

| 场景 | 结果 |
| --- | --- |
| **A 智能切割开** | `20261106/20261106_1425-1839.m4a`，音频 **59.01 分**、墙钟 4:14:04，切割点=**静音片段**；下一段 `1839-2253` 同样 59.01 分 |
| B 智能切割关 | 到硬上限才切，音频正好 60.00 分，切割点落在语音中（对照用） |
| C 持续说话 | 全程无静音，音频 60.00 分时在硬上限兜底切割，不会无限超限 |
| D 跨天 | `20261106/20261106_2310-0000.m4a` 强制收尾，下一段自动进入 `20261107/20261107_0000-0414.m4a` |

> A 场景直接复现了需求举例：14:25 开始、约 18:40 收尾、文件名 `yyyyMMdd_1425-18xx`；输出音频 59.01 分，正是「接近并小于 60 分钟」。仿真实测 4 组场景全部通过断言（输出时长区间、切割点类型、命名正则、跨天目录切换）。
> 该仿真验证的是**切割决策逻辑与命名生成**，不是真机录音；真机上静音片段的实际分布由 Silero VAD 决定。

**双条件切割仿真**（同一逐帧模型，验证 OR 与「先到先切」；压缩格式按 64 kbps、WAV 按 16 kHz 单声道）：

| 配置 | 触发条件 | 输出 |
| --- | --- | --- |
| 只按时长 60 分钟 | 时长软上限 | 59.00 分 / 27.01 MB，静音点收尾 |
| 只按大小 100 MB | 大小软上限 | 217.46 分 / 99.54 MB |
| **双条件 60 分钟 + 100 MB** | **时长先到** | **59.00 分 / 27.01 MB** |
| 双条件 600 分钟 + 100 MB | 大小先到 | 217.46 分 / 99.54 MB |
| 双条件 60 分钟 + 100 MB（WAV 16k） | 大小先到 | 53.62 分 / 98.18 MB |
| 两个条件都关 | — | 全程不切割 |
| 双条件但关闭智能切割 | 时长硬上限 | 正好 60.00 分硬兜底 |

> 压缩格式 60 分钟仅约 27 MB，故「60 分钟 + 100 MB」实际由时长先触发；WAV 16 kHz 下 100 MB 只够约 55 分钟，改由大小先触发。这正是双条件 OR 的意义 —— 两个上限只需守住一个。

### 人声检测有效性（离线实测）

取 2.92 秒真实人声（16 kHz / 16-bit），生成**相同 RMS** 的白噪声、440 Hz 纯音、合成音乐，以及「人声+噪声」「人声+键盘瞬态」，比较旧版 WebRTC GMM 与新版 Silero 判为「人声」的帧占比：

| 等响度信号 | Silero (P>0.5) | WebRTC GMM mode 2 |
| --- | --- | --- |
| 真实人声 | 87.9% | 93.2% |
| 白噪声 | **0.0%** | 2.7% |
| 440 Hz 纯音 | **0.0%** | 2.7% |
| **合成音乐** | **0.0%** | **30.8%** ← GMM 明显误判 |
| **人声 + 噪声 (0dB)** | **41.8%** | **21.2%** ← 抗噪能力约翻倍 |
| 人声 + 键盘瞬态 | 86.8% | 95.9% |

> 对照：单纯音量阈值在响度相同时会把以上全部 100% 判为语音。

**端到端流式模拟**（复刻 Kotlin 的 20ms 帧 + 512 样本累积 + 状态机）：30 秒信号由「2s 人声 / 1.5s 静音 / 1.5s 等响度噪声」循环构成，理论人声占比 40%。默认配置下实际只写入 **51.8%（15.5 秒）**，丢弃静音/噪声 **48.2%**；全量录制则会写入 30.0 秒。

**阈值扫描**（同一 30 秒信号的写入占比）：0.30 → 59.2%、0.40 → 57.3%、**0.50 → 51.8%**、0.60 → 48.8%、0.70 → 43.8%，与「调低更灵敏、调高更严格」一致。

### IMA 自动上传（本次新增）

**COS V5 签名交叉验证**：以腾讯云官方「服务端签名实践」的 Node 实现为基准，与 `ImaApi.kt` 的 Kotlin 逻辑逐行复现对比：

| 中间量 | 结果 |
| --- | --- |
| `SignKey` = HMAC-SHA1(SecretKey, KeyTime) | 一致 |
| `SHA1(HttpString)` | 一致 |
| `Signature` = HMAC-SHA1(SignKey 字符串, StringToSign) | 一致 |
| 完整 `Authorization` 串 | 一致 |

关键点：第二次 HMAC 的密钥是第一次结果的 **hex 字符串而非原始二进制**；`x-cos-security-token` 单独作为请求头、不参与签名。路径编码也做了验证：ASCII 安全字符原样保留，中文与空格按 UTF-8 百分号编码。

**上传队列逻辑仿真**（复现 `UploadQueue` / `ImaUploader` 的判定分支）：

| 场景 | 体积 | 时长 | 结果 |
| --- | --- | --- | --- |
| M4A 64 kbps · 60 分钟（默认配置） | 27.5 MiB | 60 分 | 上传成功，完成 1 |
| WAV 16 kHz · 60 分钟 | 109.9 MiB | 60 分 | 超限跳过（>100 MB） |
| WAV 44.1 kHz · 60 分钟 | 302.8 MiB | 60 分 | 超限跳过 |
| M4A · 切割设为 180 分钟 | 82.4 MiB | 180 分 | 时长超限跳过（>2h） |
| 前 3 次网络失败后成功 | 27.5 MiB | 60 分 | 退避 60/120/240 s 后成功 |
| 成功后重复入队同一文件 | — | — | 指纹去重，不重复上传 |

退避序列实测 `60 → 120 → 240 → 480` 秒，上限 30 分钟，24 次后停止自动重试。

**文件夹列表解析仿真**（复现 `ImaApi.listFolders`，7 组响应形态，与修复前逐项对比）：

| 响应形态 | 修复前 | 修复后 |
| --- | --- | --- |
| `knowledge_list` 里 `media_type=99` 与文件混排 | 0 个（复现「根目录没有子文件夹」） | 2 个文件夹 |
| `folder_list` 为空、文件夹在 `knowledge_list` | 0 个 | 2 个 |
| `FolderInfo`（`folder_id` + `name`） | 1 个 | 1 个 |
| `folder_info` 嵌套 / `is_folder` 标记 | 0 个 | 1 个 |
| 只有普通文件 | 0 个（正确） | 0 个（不误判） |
| `retcode!=0` 失败响应 | 静默当成功、返回空列表 | 抛出明确错误 |

> 同时修复 `post()` 只检查 `code` 不检查 `retcode`：IMA 统一响应是 `{retcode, errmsg, data}`，失败时旧实现会当成成功并返回空列表，掩盖真实原因。

> 这些验证覆盖的是**协议字段、签名算法与队列判定逻辑**，不等于 IMA 服务端实际接受请求 —— 真机上仍需用「测试连接」和「立即同步」确认。

### 崩溃恢复与 IMA 在录文件拦截（本轮新增）

**PartRecovery 行为仿真（ADTS 版）**（复现 `PartRecovery.recover()` + `M4aMerger.merge()`：模拟一次 M4A 录制被强杀 —— 真实数据是 `.parts/` 目录里的 ADTS `.aac` 分片，无空 `.part` 容器，最后一个分片被截断）：

| 检查项 | 结果 |
| --- | --- |
| 合并产出的真实文件 | `20261106_1425-1840.m4a`（2560 字节 = 2 个完整分片 + 1 个截断分片，remux 后可播放） |
| 误生成的损坏（0 字节）文件 | **无**（ADTS 分片逐帧可读，截断的最后一片也被合并；绝不再生成「能生成但打不开」的文件） |
| 结果目录内容 | 仅 1 个正常 `m4a`，无空容器、无重复 |

**文件列表时长解析仿真**（来自文件名 `yyyyMMdd_HHmm-HHmm`，跨午夜自动 +24h）：

| 文件名 | 解析时长 | 结果 |
| --- | --- | --- |
| `20261106_1425-1840.m4a` | 255 分 | OK |
| `20261106_2310-0000.m4a`（跨天） | 50 分 | OK |
| `20261106_2359-0001.m4a`（跨天） | 2 分 | OK |
| `garbage_name.m4a`（非法名） | 0 分 | OK |

**IMA 在录文件拦截仿真**（复现 `ImaUploader.isInProgressRecording()`）：

| 路径 | 判定在录 | 结果 |
| --- | --- | --- |
| `20261106_1425-1840.m4a`（已收尾） | False | OK |
| `20261106_1425-REC-1-16000.m4a.part`（容器） | True | OK |
| `…m4a.part.parts/000001.m4a`（分片） | True | OK |
| `.inprogress/x.m4a`（隐藏临时目录） | True | OK |

> 仿真验证的是**修复后的恢复判定、时长解析与在录拦截分支**，不是真机录音；真机上的分片分布与文件系统行为仍需在设备上确认。

### 构建与代码校验

- ✅ **v1.8**：`assembleDebug` **BUILD SUCCESSFUL**（`compileDebugKotlin` / `mergeDebugResources` / `processDebugMainManifest` / 两个 ABI 的 CMake 原生编译全通过）；`aapt dump badging` 确认 `versionCode 9 / versionName 1.8`、minSdk 26 / targetSdk 34；`aapt dump xmltree` 确认 `RecordTileService` + `QS_TILE` + `BIND_QUICK_SETTINGS_TILE` + `ACTIVE_TILE` 已入包；新增 `tvWallCurrent` / `tvWrittenCurrent` 布局 id 与 `findViewById` 引用闭环
- ✅ **v1.9**：`assembleDebug` **BUILD SUCCESSFUL**；`aapt dump badging` 确认 `versionCode 10 / versionName 1.9`；`aapt dump xmltree` 确认 `QS_TILE_PREFERENCES`（长按磁贴打开应用）与 `TOGGLEABLE_TILE` 已入包；两张时长卡片改为「总计 / 本段」分组，新增 `tvSavedCurrent` 布局 id 与 `findViewById` 引用闭环；`RecordingService` 分段起点改锚定会话起点，`fileStartRealtime` 旧逻辑零残留
- ✅ **v1.10**：`assembleDebug` **BUILD SUCCESSFUL**（含新增矢量资源 / Manifest / Kotlin 全通过）；`aapt dump badging` 确认 `versionCode 11 / versionName 1.10`；`aapt dump xmltree` 确认 `ic_qs_tile_idle` 已入包且磁贴服务 `android:icon` 指向熄灭态；`RecordTileService.refresh()` 按 `recording` 切换实心/空心图标，`requestUpdate()` 在 `RecordingService` 启动与收尾两处调用，`requestListeningState` 调用链完整
- ✅ **v1.11**：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin / Manifest / 两个 ABI CMake 原生编译全通过）；`aapt dump badging` 确认 `versionCode 12 / versionName 1.11`；`aapt dump xmltree` 确认 `RecordingService` 的 `stopWithTask=false` 已入包；dex 内确认 `Prefs.isAlive` / `Prefs.beat` / `settleUiState` / `updateForegroundNotification` 调用链；`notifyStatus` 已不再调用 `NotificationManager.notify()`，改走 `startForeground()` 更新；源码包未新增文件、清单与 v1.10 一致
- ✅ **v1.12**：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / XML / Manifest / 两个 ABI CMake 全通过）；`aapt dump badging` 确认 `versionCode 13 / versionName 1.12`；`aapt dump xmltree` 确认 `ScheduleReceiver` 与 7 个广播 action、`SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM` / `RECEIVE_BOOT_COMPLETED` 权限入包；APK 内 `assets/tts/` 15 个 PCM 片段全部打入；dex 内确认 `ScheduleManager` / `ScheduleStore` / `TimeAnnouncer` / `AnnounceSettings` 调用链；新增布局 `dialog_schedule` / `item_schedule` 的 id 与 `findViewById` 引用闭环。编译期发现并修复 Kotlin **嵌套块注释陷阱**（注释里 `assets/tts/*.pcm` 的 `/*` 意外开启嵌套注释），并消除了 2 处编译警告
- ✅ **v1.12.1（紧急修复）**：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / 两个 ABI CMake 原生编译通过）；`aapt dump badging` 确认 `versionCode 14 / versionName 1.12.1`；**JVM 复现根因**：`ByteBuffer.allocate(640).put(105920 字节)` 抛 `BufferOverflowException`（= 修复前一次写入整段播报 PCM），按 640 字节分块成 166 块后 **0 溢出 / 105920 字节全量写入**；`writePcm` 分块、`M4aEncoder.write` 前置保护、播报 `runCatching` 隔离、`ScheduleStore.nextHint()` 兜底四处改动均编译入 dex；`apksigner verify` v2 通过，`assets/tts/` 15 个片段仍完整入包
- ✅ **v1.12.2（主界面精简）**：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / XML 资源 / 两个 ABI CMake 全通过）；`aapt dump badging` 确认 `versionCode 15 / versionName 1.12.2`；全项目 grep 确认 `tvOutputRoot` / `tvUploadInfo` / `tvCurrentFile` / `tvFileInfo` 四个旧 id **零残留**，`tvTotalCount` / `tvSegmentFile` 完成 `layout id ↔ findViewById ↔ render` 引用闭环；`ExternalStore` 失效 import 已清理；布局删除整张底部卡（净减约 70dp），三个等权弹性 Space 与 `fillViewport` 兜底保持原样
- ✅ **v1.12.3（设置页说明改造）**：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / XML 资源 / 两个 ABI CMake 全通过）；`aapt dump badging` 确认 `versionCode 16 / versionName 1.12.3`；布局经 `ElementTree` 解析通过，计数 `tag=hint` **21**、`tag=hintToggle` **11**、`ic_info` 引用 **11**、说明 `visibility=gone` **21**，与 10 个区块 + 1 条底部提示一一对应；全项目 grep 确认旧说明文案零残留（含「最多只丢最后 2 分钟」「每 5 秒 fsync」两处不实表述）；`R.id.settingsRoot` 与 `setupHintToggles` / `collectTagged` / `bindHintToggle` 调用链编译入 dex；`apksigner verify` v2 通过，源码包清单与 v1.12.2 一致
- ✅ **v1.13（睡眠档 + 同步四态）**：`assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量零警告 / XML 资源 / 两个 ABI CMake 全通过）；`aapt dump badging` 确认 `versionCode 17 / versionName 1.13`；静态自检 `pbSyncSpin` / `btnSelectDay` / `miUpload` / `ivMenuUpload` / `tvMenuUpload` 五个新 id 完成引用闭环，`bg_sync_ring.xml` 等 4 个 XML 经 `ElementTree` 解析通过；离线仿真 `AdaptiveDecimation` 睡眠档状态机（静音 30s 入睡、电平抬升 3 帧内唤醒、充电/观察窗/冷却期不入睡）与 `putToCosOnce` 分块进度（总写入字节 == `file.length()`、进度单调到 100）均符合预期；`apksigner verify` v2 通过
- ✅ **报时规则离线仿真**：Python 复现 `TimeAnnouncer.phrase()`，遍历 **24×60=1440 个时间点**，零缺失片段引用；短语拼接时长 min 2.02s / max 4.16s / avg 3.31s；按同一规则生成 `14:32` 样例 WAV，经 `ffprobe` 确认 `pcm_s16le / 16000Hz / mono / 4.01s` 格式正确（离线验证的是**片段覆盖与拼接规则**，音色与真机播放效果仍需设备确认）
- ✅ 本轮改动后 `assembleDebug` **BUILD SUCCESSFUL**（Kotlin 全量源码**零警告**）；LAME 两个 ABI 的 CMake 原生编译通过
- ✅ `apksigner verify` v2 通过；`aapt2 dump xmltree` 确认 `INTERNET` / `ACCESS_NETWORK_STATE` 已写入 Manifest
- ✅ dex 内确认 `FileListActivity`（含 `activity_file_list` / `file_list_item` / `file_list_header` 三套布局与 `ic_play` / `ic_pause` / `ic_trash` / `ic_refresh` 图标）、`ImaApi / ImaConfig / ImaPicker / ImaUploader / UploadQueue / UploadItem / QueueStats` 全部入包；新增布局 id / drawable / color 引用闭环
- ✅ 资源引用、findViewById ↔ layout id（含文件列表 `recycler` / `btnPlay` / `btnSync` / `pbProgress` / `ivCheck`、弹窗 `miRename` / `miShare` / `miDelete` / `miCancel`）、Manifest 组件、LAME JNI 符号一致性检查通过
- ✅ 首次编译发现并修复 Kotlin 字符串插值歧义（`$why后上传` 被当成变量名），统一改为 `${why}` / `${http}`
- ✅ `apksigner verify` 通过（v2 签名）；`aapt2 dump badging` 校验包名、minSdk 26 / targetSdk 34、启动 Activity
- ✅ APK 内确认 `assets/silero_vad.onnx`、MIT 许可证、`libonnxruntime*.so` 与 `liblame_jni.so` 齐全
- ✅ `aapt2` 确认 `values-night/` 夜间语义色、两个布局、图标、`SettingsActivity` / `RecorderApp` 均已入包
- ✅ 用 Kotlin 编译器编译纯 JVM 层并跑冒烟测试：短促噪声整段丢弃 / 连续对话写入 / **阈值 0.49↔0.51 边界** / hangover / pre-roll / 44.1kHz 重采样 / **阈值滑块 51 档往返** / 配置序列化往返，全部通过（过程中发现并修复了 `progressFromThreshold` 的浮点截断 bug）
- ✅ LAME 20 个 C 源文件编译链接通过；实际编码出有效 MP3（`MPEG ADTS, layer III, v2, 64 kbps, 16 kHz, Monaural`）
- ✅ 资源引用、findViewById ↔ layout id（含新增 `switchSplitDuration` / `etSplitMinutes` / `switchSplitSize` / `etSplitSizeMB`）、Manifest 组件、LAME JNI 符号、CMake 引用一致性检查通过；旧 `HHmmss_NNN` 命名、旧 `SplitMode` 三选一及旧布局 id `spinnerSplitMode` / `etSplitValue` 零残留

**仍需真机验证**：真机录音效果、**v1.13 睡眠档在真实底噪环境下能否稳定进入「睡眠」、有人开口时是否不漏字头（尤其远场轻声）、稳态/起伏底噪下的实际省电幅度、四态同步标识在上传过程中的观感与圆环转速、批量上传时「待同步→正在同步→已同步」流转是否正确、「全选本日」在多天大量文件下的响应**、**v1.12 定时任务在目标 ROM 上是否准时触发（尤其息屏/Doze 下定时「开始」能否由系统组件成功拉起麦克风 FGS）、精确闹钟权限被关后的降级表现、「仅一次」任务执行后是否正确停用、常驻通知展开态「下次 HH:mm」是否可见、时间播报的音色/音量/时长是否可接受、播报是否紧贴人声且不外放、静音阈值触发是否符合预期**、**v1.11 强杀 / 从最近任务划掉后常驻通知是否被系统自动移除、磁贴是否在心跳超时（约 15 秒）后自动熄灭、START_STICKY 在目标 ROM 上是否确实自动续录、电池优化白名单引导跳转是否可用**、**v1.10 磁贴图标在录音中/待机时的亮灭观感（厂商 ROM 对 INACTIVE 图标的降透明度幅度不同，空心描边的清晰度需实机确认）、从通知或主界面启停后磁贴是否即时切换、磁贴长按在各厂商控制栏里是否确实拉起应用主界面（个别 OEM 可能改写长按行为）、单击启停、通知展开后「停止录音」按钮是否可见、只有一段时「本段/总计」两个时长是否严格相等、切割瞬间本段是否重新计时**、ONNX Runtime 在目标设备上的实际加载与推理、智能切割在真实语音流上的静音片段分布、MediaCodec/MediaMuxer 封装、`close()` 后重命名在各文件系统上的表现、深色模式实际观感、前台服务在目标系统版本上的表现、7×24 稳定性，以及 **IMA OpenAPI 的实际响应结构（含 `get_knowledge_list` 在真实账号下返回的文件夹字段）、COS 上传签名是否被服务端接受、音频上传后 IMA 的转写结果**（沙箱无 Android 设备/模拟器，也没有你的 API Key，无法端到端跑通上传）。`useLegacyPackaging` 压缩 `.so` 是 Android 标准做法，但若在特定机型遇到 `UnsatisfiedLinkError`，可去掉该配置重新构建。

---

## 九、许可

- 本工程 Kotlin/Java/C 桥接代码可自由使用、修改。
- 内嵌的 **LAME 3.100** 采用 **LGPL**，许可证全文见 `app/src/main/cpp/lame/LICENSE`。闭源分发请遵守 LGPL 关于动态链接与源码提供的义务。
- **Silero VAD v4** 采用 **MIT**，许可证全文见 `app/src/main/assets/silero_vad_LICENSE.txt`；模型由 sherpa-onnx 项目导出（仅保留 16 kHz 分支）。
- **ONNX Runtime Mobile** 采用 **MIT**，通过 Maven 依赖 `com.microsoft.onnxruntime:onnxruntime-android:1.19.2` 引入。
