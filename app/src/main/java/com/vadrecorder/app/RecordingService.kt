package com.vadrecorder.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.vadrecorder.app.audio.AdaptiveDecimation
import com.vadrecorder.app.audio.AudioEncoder
import com.vadrecorder.app.audio.EncoderParams
import com.vadrecorder.app.audio.Encoders
import com.vadrecorder.app.audio.SceneAdvisor
import com.vadrecorder.app.audio.SileroVad
import com.vadrecorder.app.audio.SmartVad
import com.vadrecorder.app.ima.ImaUploader
import com.vadrecorder.app.storage.ExternalStore
import com.vadrecorder.app.storage.PartRecovery
import com.vadrecorder.app.util.FormatUtil
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 7*24 小时录音前台服务。
 *
 * 处理链路：
 *   AudioRecord(16bit PCM) -> SmartVad(Silero 神经网络 VAD + 对话段状态机)
 *     -> (仅人声对话段) -> AudioEncoder -> 日期文件夹/分段文件
 *
 * 关键设计：
 *  - 人声判定由端侧 Silero VAD(LSTM, ONNX Runtime Mobile) 输出概率，不是音量阈值，
 *    也不依赖浅层 GMM：等响度的风扇、键盘、纯音、音乐、电视背景声会被判为非语音。
 *  - SmartVad 每次返回「本次应写入的帧列表」，为空则不调用 encoder.write()，
 *    静音/噪声永远不会落盘。
 *  - 输出目录：应用专属目录/Recordings/yyyyMMdd/（主文件），并可按用户选择
 *    额外复制到自定义目录的同名 yyyyMMdd/ 下。
 *  - 切割基准：时长按「实际写入文件的音频时长」，大小按编码器实时输出字节数；
 *    两个条件可同时启用，任一先到即切（OR）。
 *  - 智能切割：软上限 = 硬上限 - 搜索窗口，越过软上限后在第一个「本就要被 VAD
 *    丢弃的无人声片段」处收尾，输出时长接近且小于硬上限。
 *  - 文件命名 yyyyMMdd_HHmm-HHmm.<ext>；写入期间用 .part 临时名。
 *
 * 崩溃安全（本次重点）：
 *  - 每 [SYNC_INTERVAL_MS] 调用 encoder.sync()：WAV 回写头、MP3 flush、
 *    M4A 按 [RecordingConfig.checkpointMinutes] 固化成完整分片；WAV/MP3 的 fsync
 *    由编码器内部节流到 30 秒一次，close() 时仍强制落盘。
 *  - 进程被强杀 / 从最近任务划掉时不会执行 close()，但已写入的数据始终在磁盘上；
 *    [PartRecovery] 在下次进程启动时把残留 .part / .parts 修成可播放文件并命名、入队。
 *  - 停止录音有 [STOP_WAIT_MS] 看门狗，UI 不会无限停在「saving」；
 *    即使收尾超时，残留分片也会在下次启动时恢复。
 */
class RecordingService : Service() {

    companion object {
        const val ACTION_START = "com.vadrecorder.app.action.START"
        const val ACTION_STOP = "com.vadrecorder.app.action.STOP"

        /**
         * 主界面「检测频率 / 场景」两个下拉在录音进行中改档：即时生效而不切断语音。
         *  - 频率：`silero.setDecimation()` 只改变下一帧的推理节拍，不碰写入/切割，可即时切；
         *  - 场景：SmartVad 的四个参数是状态机水位，必须排队到 `isSafeSplitPoint`
         *    （确认静音）才 `reconfigure`，绝不切碎一句话；切回智能时重置 SceneAdvisor。
         */
        const val ACTION_SET_VAD_MODE = "com.vadrecorder.app.action.SET_VAD_MODE"
        const val EXTRA_SMART_FREQ_NEW = "smart_freq_new"
        const val EXTRA_FIXED_DECIMATION = "fixed_decimation"
        const val EXTRA_SMART_SCENE_NEW = "smart_scene_new"
        const val EXTRA_VAD_THRESHOLD = "vad_threshold"
        const val EXTRA_VAD_MIN_SPEECH = "vad_min_speech"
        const val EXTRA_VAD_HANGOVER = "vad_hangover"
        const val EXTRA_VAD_PREROLL = "vad_preroll"

        private const val TAG = "RecordingService"
        private const val CHANNEL_ID = "vad_recording"
        /** 前台服务通知 ID；[RecorderApp] 进程启动自愈时也用它清掉上一世的僵尸通知 */
        const val NOTIFICATION_ID = 1001
        private const val UI_UPDATE_INTERVAL_MS = 150L
        /** 息屏 / 界面不可见时把状态刷新降到 5 秒一次（无订阅者时界面刷新纯属空转） */
        private const val UI_IDLE_INTERVAL_MS = 5_000L
        /** 通知栏本就不需要每秒重建；30 秒刷一次足够且不打扰用户 */
        private const val NOTIFY_INTERVAL_MS = 30_000L
        /** 周期性固化间隔：把已写数据变成「进程被杀也不丢」的状态 */
        private const val SYNC_INTERVAL_MS = 5_000L
        /** 充电状态 sticky 兜底间隔：插拔广播已即时更新，这里只做最终一致校准 */
        private const val CHARGING_CHECK_INTERVAL_MS = 60_000L
        /** 停止录音时等待收尾线程的最长时间，超时直接让服务退出，避免一直 saving */
        private const val STOP_WAIT_MS = 15_000L
        /**
         * 静音点停止的等待上限：连续说话（始终等不到静音点）时，最多等这么久就强制停，
         * 否则用户点了停止可能永远没反应。正常有句间停顿的话几秒内就命中静音点。
         */
        private const val SAFE_STOP_TIMEOUT_MS = 20_000L
        private const val DB_FLOOR = -60f
        /** WAV 的 RIFF size 是 32 位无符号，单文件不能超过 4GB */
        private const val WAV_SAFE_LIMIT = 3_900_000_000L
        private const val SAFE_SILENCE_FRAMES = 3
        private const val PART_SUFFIX = ".part"
        /**
         * 麦克风掐断检测：连续这么久「精确全 0」PCM 即判定被系统后台静音/挂起。
         * 真实麦克风即使环境安静也有量化底噪，几乎不可能连续数秒样本全 0；
         * 锁屏后 ROM 撤销麦克风访问时，AudioRecord 持续返回全 0 缓冲区（read>0），
         * 这类静音不会触发空读保护，必须单独识别以触发采集链路自恢复。
         * 取 6 秒：足够长以避开启动/切换瞬间的零帧，又不至于让用户等太久。
         */
        private const val MIC_MUTE_DETECT_MS = 6_000L
        /** 判定掐断后重建 AudioRecord 的重试间隔：权限恢复前会周期性重试 */
        private const val MIC_RECOVER_RETRY_MS = 3_000L
        /** read 持续错误这么久仍恢复不了才真正停录并告知（正常来电/录像远小于此） */
        private const val MIC_GIVE_UP_MS = 30_000L
        /**
         * 音频焦点标志「过时」判定：部分 ROM 在 App 退到后台时撤销音频焦点，却不回调
         * AUDIOFOCUS_GAIN，导致 audioFocusLost 永远为 true。若此时麦克风已连续读到这么久
         * 的有效音频（非全 0），就以真实音频为准认定焦点标志已过时并复位，解除挂起。
         * 否则「挂起期不计时」会让 UI 时长永久冻结（v1.16.1 修复的卡死 bug）。
         */
        private const val FOCUS_STALE_AUDIO_MS = 600L
        /**
         * v1.16.3：麦克风「长时间不可用」阈值。挂起超过此时长即判定为长时挂起：
         * ①落盘 MIC_LONG_MUTE 事件（下次开 App 告知漏录时长）；
         * ②在挂起起点封口当前段、恢复后自动开新段，避免相隔数小时的音频塞进同一文件；
         * ③写 Prefs.longMute，让磁贴/通知/主界面显示异常态。
         * 取 60s：来电 / 录像抢占远小于此，不会误报；真正的长时掐断才算「长时间」。
         */
        private const val LONG_MUTE_ALERT_MS = 60_000L
        /**
         * 非正常停止提醒通知 ID：与前台录音通知 [NOTIFICATION_ID] 分开，
         * 用一条独立的、会震动/发声的普通通知告知用户「录音为何停了」。
         */
        private const val STOP_ALERT_NOTIFICATION_ID = 1002
        /** 停止提醒通知渠道（IMPORTANCE_HIGH，确保能弹出） */
        private const val STOP_ALERT_CHANNEL_ID = "vad_stop_alert"

        /**
         * 返回 [wall] 所在「本地日」的 [当天 0 点, 次日 0 点)。
         * SimpleDateFormat 默认用本地时区，这里 Calendar 也用本地时区，二者一致；
         * 只在跨天（或系统时间被回拨）时调用一次，避免每 20ms 做一次昂贵的格式化。
         */
        private fun dayBounds(wall: Long): LongArray {
            val c = Calendar.getInstance().apply {
                timeInMillis = wall
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val start = c.timeInMillis
            c.add(Calendar.DAY_OF_YEAR, 1)
            return longArrayOf(start, c.timeInMillis)
        }
    }

    private var config: RecordingConfig = RecordingConfig()

    @Volatile
    private var running = false
    /**
     * 主线程收到的「安全点操作」请求，录音线程每帧读取、在 isSafeSplitPoint 时消费并复位。
     * 切段与停止分开两个标志：同刻 STOP 优先，两者都置时录音线程先切段再停。
     * volatile 保证跨线程可见，整段请求只是布尔量、无撕裂风险。
     */
    @Volatile
    private var splitRequested = false
    @Volatile
    private var stopRequested = false
    /** 停止请求的最晚兜底时刻（elapsedRealtime）；到点即使没静音点也强制收尾 */
    @Volatile
    private var stopDeadlineMs = 0L
    private var recordThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    /** 本次服务生命周期内是否已发过「录音可分享」提醒，避免 finish 多次调用重复通知 */
    private var shareNoticePosted = false

    /**
     * 运行期 VAD 档位（由主线程通过 [ACTION_SET_VAD_MODE] 设置，
     * 录音线程每帧读取，全部 volatile）。
     *
     * 关键约束：**绝不切断语音**。频率只改 `silero.setDecimation()`（下一帧推理节拍，
     * 不碰写入/切割），可以即时切；而 SmartVad 的四个参数是状态机正在用的水位，
     * 半句话中间改会切句/丢字，所以固定场景的参数一律先排队到 [pendingVadParams]，
     * 等 `vad.isSafeSplitPoint`（确认静音）才 reconfigure。
     */
    @Volatile
    private var smartSceneOn = true
    @Volatile
    private var smartFreqOn = true
    /** 固定降频档（智能频率关闭时生效）；可由主界面下拉即时修改 */
    @Volatile
    private var runtimeDecimation = RecordingConfig.VAD_DECIMATION_DEFAULT
    /** 待在安全点应用的一组固定 VAD 参数；null = 无待应用。整对象一次替换，避免撕裂 */
    @Volatile
    private var pendingVadParams: VadParams? = null
    /** 切回智能场景后，需在安全点重置 SceneAdvisor 让它重新接管参数 */
    @Volatile
    private var sceneResetPending = false
    /** 设备是否正在充电：充电时智能档不降频（保持全速推理） */
    @Volatile
    private var isCharging = false
    /** 插拔电源的即时监听；配合每 5 秒 sticky 兜底，覆盖漏发广播的 ROM */
    private var powerReceiver: BroadcastReceiver? = null

    // ---- 音频焦点：检测「别的 App 抢麦克风」（打电话 / 录像 / 语音消息等）----
    // 录音本身不申请焦点也会在别人拿走焦点时收到 AUDIOFOCUS_LOSS 回调吗？不会——
    // 必须先 requestAudioFocus 才会被纳入焦点持有者、才会收到变化通知。这里请求
    // GAIN_TRANSIENT 并监听：LOSS/LOSS_TRANSIENT 即视为被抢占，进入「挂起等待恢复」；
    // GAIN 即视为归还，触发重建。它与 v1.14.4 的全 0 检测互补：全 0 覆盖 ROM 静音，
    // 焦点覆盖「被别的 App 合法抢占」（此时 read 可能返回错误码而非全 0）。
    @Volatile
    private var audioFocusLost = false
    private var audioFocusCallback: android.media.AudioManager.OnAudioFocusChangeListener? = null

    /** 本轮会话是否已因异常停止而落盘/提示过，避免 fail→finally 重复通知 */
    private var stopAlertSent = false

    /** 运行期排队的一组 VAD 手动参数（切固定预设 / 一键改回手动时用） */
    private data class VadParams(
        val threshold: Float,
        val minSpeechMs: Int,
        val hangoverMs: Int,
        val preRollMs: Int
    )

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            // 手动停止也走「静音点停」：不在句子中间切断，与定时 STOP 行为一致
            ACTION_STOP -> requestStopAtSafePoint()

            ScheduleManager.ACTION_SCHEDULED -> {
                // 定时任务到点：由 AlarmManager（系统组件）发 getForegroundService
                // PendingIntent 拉起服务。平台要求「5 秒内必须 startForeground()」，
                // 因此只要本次是空实例（!running），无论最终决策是什么，先补一次
                // 前台通知满足约束（走 startForeground 而非 notify，不留僵尸通知）。
                val wasIdle = !running
                val src = requireNotNull(intent)
                val ids = src.getStringArrayExtra(ScheduleManager.EXTRA_IDS)
                // 决策含幂等判断 + 链式重挂下一个闹钟，见 ScheduleManager
                val decision = ScheduleManager.onAlarmFired(this, ids)
                if (wasIdle) startForegroundSafely()

                when (decision) {
                    ScheduleManager.Decision.START ->
                        if (!running) startRecording(Prefs.loadConfig(this) ?: RecordingConfig())
                    // 定时切段 / 停止都只在静音安全点执行，绝不切断正在说的话。
                    // SPLIT 未录音时 onAlarmFired 已返回 NOOP，这里 running 必为 true。
                    ScheduleManager.Decision.SPLIT ->
                        if (running) requestSplitAtSafePoint()
                    ScheduleManager.Decision.STOP ->
                        if (running) requestStopAtSafePoint()
                    // NOOP：已是目标状态，不启停、不写日志、不弹提示
                    ScheduleManager.Decision.NOOP -> Unit
                }

                // 空实例最终仍未进入录音（START 失败 / STOP 时已停 / NOOP）：
                // 同步移除刚补的前台通知并退出，用户无感、状态零改动。
                // 覆盖「STOP 决策却 running=false」这类 START_STICKY 恢复瞬时边界。
                if (wasIdle && !running) {
                    runCatching {
                        ServiceCompat.stopForeground(
                            this, ServiceCompat.STOP_FOREGROUND_REMOVE
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
            }

            ACTION_SET_VAD_MODE -> {
                // 进程被杀后服务尚未恢复时，主界面改档指令会凭空创建一个空服务实例：
                // 它既没有录音线程也没有前台通知，却会因 START_STICKY 常驻。直接收掉。
                if (!running) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                // 主界面两个下拉在录音中改档：即时生效。频率即时切，场景排队到安全点。
                val src = requireNotNull(intent)
                applyVadMode(
                    smartFreq = src.getBooleanExtra(EXTRA_SMART_FREQ_NEW, smartFreqOn),
                    fixedDecimation = src.getIntExtra(
                        EXTRA_FIXED_DECIMATION, runtimeDecimation
                    ).coerceIn(
                        RecordingConfig.VAD_DECIMATION_MIN,
                        RecordingConfig.VAD_DECIMATION_MAX
                    ),
                    smartScene = src.getBooleanExtra(EXTRA_SMART_SCENE_NEW, smartSceneOn),
                    params = VadParams(
                        src.getFloatExtra(EXTRA_VAD_THRESHOLD, config.vadThreshold),
                        src.getIntExtra(EXTRA_VAD_MIN_SPEECH, config.vadMinSpeechMs),
                        src.getIntExtra(EXTRA_VAD_HANGOVER, config.vadHangoverMs),
                        src.getIntExtra(EXTRA_VAD_PREROLL, config.vadPreRollMs)
                    )
                )
            }

            ACTION_START -> {
                val src = requireNotNull(intent)
                @Suppress("DEPRECATION")
                val cfg: RecordingConfig? =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        src.getSerializableExtra(
                            RecordingConfig.EXTRA_CONFIG, RecordingConfig::class.java
                        )
                    } else {
                        src.getSerializableExtra(RecordingConfig.EXTRA_CONFIG) as? RecordingConfig
                    }
                startRecording(cfg ?: RecordingConfig())
            }

            null -> {
                // 被系统回收 / 崩溃后由 START_STICKY 拉起：只要用户没有显式停止
                // （意图标记仍为 true），就用持久化配置自动续录 —— 这正是 7×24 保活。
                // 这里刻意不看 Prefs.isAlive()：进程刚重启时心跳必然是陈旧的，
                // 若据此判死就会拒绝恢复；startRecording() 会立刻重新打心跳。
                if (!running && Prefs.wasRecording(this)) {
                    val cfg = Prefs.loadConfig(this)
                    if (cfg != null) startRecording(cfg) else {
                        settleUiState()
                        stopSelf()
                    }
                } else {
                    settleUiState()
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    /**
     * 运行期切换 VAD 档位的唯一入口（由 [ACTION_SET_VAD_MODE] 调用）。
     *
     * - 频率：`runtimeDecimation` 与 `smartFreqOn` 立即更新。主循环每帧据此调
     *   `silero.setDecimation()`，只改变下一帧推理节拍，不触碰写入/切割 → 可即时切。
     * - 场景：智能关 → 把固定参数排队到 [pendingVadParams]，等 `SmartVad` 确认静音
     *   才 reconfigure（不切断语音）；智能开（且之前是固定）→ 置 [sceneResetPending]，
     *   让 SceneAdvisor 在安全点 reset 后重新接管，避免旧 `appliedId` 卡住不切换。
     */
    private fun applyVadMode(
        smartFreq: Boolean,
        fixedDecimation: Int,
        smartScene: Boolean,
        params: VadParams
    ) {
        runtimeDecimation = fixedDecimation
        smartFreqOn = smartFreq
        if (smartScene) {
            if (!smartSceneOn) sceneResetPending = true
            pendingVadParams = null
        } else {
            pendingVadParams = params
            sceneResetPending = false
        }
        smartSceneOn = smartScene
        RecordingState.update {
            copy(
                smartSceneEnabled = smartScene,
                smartFreqEnabled = smartFreq,
                smartSceneName = "",
                smartFreqLevel = if (smartFreq) smartFreqLevel else runtimeDecimation
            )
        }
    }

    // ---------------------------------------------------------------------
    // 音频焦点：抢占检测（打电话 / 录像 / 语音消息等别的 App 抢麦克风）
    // ---------------------------------------------------------------------

    /**
     * 请求音频焦点只为「进入焦点持有者名单」，从而被系统通知焦点变化。
     * 用 AUDIOFOCUS_GAIN_TRANSIENT —— 表达「临时占用」，与 7×24 录音语义相符，
     * 也不至于永久霸占焦点影响来电铃声等。失败也不影响录音本身（全 0 检测兜底）。
     */
    @SuppressLint("MissingPermission")
    private fun requestAudioFocusForMic() {
        val am = getSystemService(android.media.AudioManager::class.java) ?: return
        audioFocusLost = false
        if (audioFocusCallback != null) return
        val cb = android.media.AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                android.media.AudioManager.AUDIOFOCUS_LOSS,
                android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    if (!audioFocusLost) {
                        audioFocusLost = true
                        Log.w(TAG, "音频焦点被其它应用抢占($change)，等待归还后重建采集")
                    }
                }
                android.media.AudioManager.AUDIOFOCUS_GAIN -> {
                    if (audioFocusLost) {
                        audioFocusLost = false
                        Log.i(TAG, "音频焦点已归还，恢复采集")
                    }
                }
            }
        }
        audioFocusCallback = cb
        val result = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = android.media.AudioAttributes.Builder()
                    // USAGE_MIC 在部分较旧的 android.jar 里没有，用语义最接近的
                    // 语音通信 + 语音内容；目的只是进入焦点持有者名单以监听抢占。
                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = android.media.AudioFocusRequest.Builder(
                    android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener(cb)
                    .build()
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    cb,
                    android.media.AudioManager.STREAM_MUSIC,
                    android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }
        }.getOrDefault(android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        if (result != android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TAG, "音频焦点请求未获授予($result)，抢占检测退化为 read 错误 + 全 0 检测")
        }
    }

    private fun abandonAudioFocus() {
        val am = getSystemService(android.media.AudioManager::class.java) ?: return
        audioFocusCallback?.let { cb ->
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // abandonAudioFocusRequest 需要同一个 request 实例；这里没有保留，
                    // 用旧 API 按 callback 放弃（各 API 级别都受支持，O+ 亦兼容）。
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(cb)
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(cb)
                }
            }
        }
        audioFocusCallback = null
        audioFocusLost = false
    }

    // ---------------------------------------------------------------------
    // 非正常停止提醒（v1.15）
    // ---------------------------------------------------------------------

    /**
     * 记录一次异常停止并尽量发即时通知。进程活着时通知能立刻到达；进程将死时
     * 通知可能发不出，但事件已同步落盘，下次打开 App 由 MainActivity 弹窗补告知。
     * [reason] 与 [detail] 同时写入落盘事件和通知正文。
     */
    private fun alertStopped(reason: StopEventStore.Reason, detail: String = "") {
        StopEventStore.note(this, reason, detail)
        if (stopAlertSent) return
        stopAlertSent = true
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    STOP_ALERT_CHANNEL_ID, "录音中断提醒", NotificationManager.IMPORTANCE_HIGH
                ).apply { description = "录音意外停止时及时告知" }
                nm.createNotificationChannel(ch)
            }
            val openPi = PendingIntent.getActivity(
                this, 2, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val text = "录音已停止：${reason.label}" + if (detail.isNotBlank()) "（$detail）" else ""
            val notification = NotificationCompat.Builder(this, STOP_ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_record)
                .setContentTitle("录音意外中断")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .build()
            nm.notify(STOP_ALERT_NOTIFICATION_ID, notification)
        }.onFailure { Log.w(TAG, "发送停止提醒失败（事件已落盘）：${it.message}") }
    }

    // ---------------------------------------------------------------------
    // 充电状态（充电时智能档不降频）
    // ---------------------------------------------------------------------

    /** 读 sticky 电池广播的当前值；registerReceiver(null, ...) 不注册常驻接收器，零持续开销 */
    private fun readChargingNow(): Boolean {
        val battery = runCatching {
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return isCharging   // 读不到就保持上次值，避免兜底校准把 true 误清
        val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged > 0 ||
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun registerChargingMonitor() {
        isCharging = false                 // 先归零，再读真实值，避免复用上次录音的残留
        isCharging = readChargingNow()
        if (powerReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                isCharging = when (intent?.action) {
                    Intent.ACTION_POWER_CONNECTED -> true
                    Intent.ACTION_POWER_DISCONNECTED -> false
                    else -> readChargingNow()
                }
            }
        }
        runCatching {
            // API 33+ 动态注册必须声明导出标志；这两个是系统广播，NOT_EXPORTED 即可收到
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
            powerReceiver = receiver
        }.onFailure {
            // 注册失败也不影响正确性：主循环每 60 秒会用 sticky 值兜底刷新
            Log.w(TAG, "充电监听注册失败，改用轮询兜底：${it.message}")
            isCharging = readChargingNow()
        }
    }

    private fun unregisterChargingMonitor() {
        powerReceiver?.let { runCatching { unregisterReceiver(it) } }
        powerReceiver = null
    }

    override fun onBind(intent: Intent?) = null

    /** 用户从最近任务划掉 App：进程随时可能被连服务一起杀掉，原本异步 15 秒的
     *  收尾看门狗根本来不及跑。先把状态**同步落盘**并清掉通知/磁贴，再做文件收尾；
     *  已写入的音频始终在磁盘分片上，由 [PartRecovery] 下次启动恢复，不会丢。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // v1.16.1：修复「开启永久隐藏后，刚开始录音退出约 10 秒就停、误报后台被划」。
        //
        // 根因：v1.16 起「隐藏」改用 setExcludeFromRecents(true)，它把本应用 task 从
        // 最近任务移除；部分 ROM（含 Android 17）会因此回调 onTaskRemoved。v1.16 同时
        // 移除了 finishAndRemoveTask，也就没人再调用 markIntentionalHide，于是下面这个
        // 标记判断恒为 false，把「隐藏导致的 task 移除」误判成「用户划掉后台」，落盘
        // TASK_REMOVED 并停录。用户看不到卡片、根本无从划掉，故可稳定复现。
        //
        // 修复：只要「永久隐藏」开关处于开启态，任何 onTaskRemoved 都不可能是用户划掉
        // （卡片不可见），一律视为隐藏 / 重建 task / 系统清理的副作用，保住录音继续跑。
        // 进程若真被杀，仍由 START_STICKY + 心跳自愈恢复，不受这里影响。
        val hidden = Prefs.hideFromRecents(this)
        val intentional = Prefs.consumeIntentionalHide(this)
        if (hidden || intentional) {
            Log.i(
                TAG,
                if (hidden) "永久隐藏态下的任务移除（非划掉），保持录音在后台继续"
                else "检测到主动隐藏导致的任务移除，保持录音在后台继续"
            )
            super.onTaskRemoved(rootIntent)
            return
        }
        // v1.15：用户从后台划掉 = 一次非正常停止，落盘原因供下次打开 App 告知。
        // 注意这里不区分「录音中」与否：即使划掉时录音已因其它原因停了，也应说明
        // 最后一次会话是怎么结束的；但已被更新/显式停止覆盖的原因以事件最后写入为准。
        if (running) alertStopped(StopEventStore.Reason.TASK_REMOVED)
        settleUiState()
        if (running) runCatching { stopRecording() }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        // 能走到这里都是「优雅退出」；强杀不会回调，那份兜底由心跳 + 启动自愈承担。
        // settleUiState() 幂等，重复调用无副作用。
        settleUiState()
        // share 模式的兜底：finish 未走到时（如直接 stopSelf）仍保证提醒发出，标记去重。
        if (!shareNoticePosted && Prefs.loadOutputMode(this) == Prefs.OUTPUT_SHARE) {
            shareNoticePosted = true
            ShareOutput.publishIfAny(this)
        }
        releaseWakeLock()
        unregisterChargingMonitor()
        abandonAudioFocus()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // 启停
    // ---------------------------------------------------------------------

    private fun startRecording(cfg: RecordingConfig) {
        if (running) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            RecordingState.update { copy(message = "缺少录音权限，无法启动") }
            stopSelf()
            return
        }

        config = cfg
        running = true
        // 每次开始录音都以配置为准重置运行期智能开关；VAD 关闭时两个智能都无从谈起
        smartSceneOn = cfg.vadSmartScene && cfg.vadEnabled
        smartFreqOn = cfg.vadSmartFreq && cfg.vadEnabled
        runtimeDecimation = cfg.vadDecimation.coerceIn(
            RecordingConfig.VAD_DECIMATION_MIN,
            RecordingConfig.VAD_DECIMATION_MAX
        )
        pendingVadParams = null
        sceneResetPending = false
        // 新一轮会话：清掉上一轮可能残留的安全点请求（异常收尾时未必消费完）
        splitRequested = false
        stopRequested = false
        stopDeadlineMs = 0L
        // v1.15：新一轮会话重置「异常停止已提示」标志；请求音频焦点以监听别的
        // App 抢占麦克风（来电/录像/语音消息），归还后自动重建采集。
        stopAlertSent = false
        registerChargingMonitor()
        requestAudioFocusForMic()
        Prefs.saveConfig(this, cfg)
        Prefs.setRecording(this, true)
        acquireWakeLock()
        // 播报开启时在主线程预热语音片段（读 assets + 重采样），
        // 录音线程里触发播报就只剩纯内存拼接，不会阻塞高优先级采集。
        if (AnnounceSettings.load(this).enabled) {
            TimeAnnouncer.preload(this, cfg.sampleRate)
        }
        startForegroundSafely()
        // 服务状态变化兜底重算闹钟链：即便上一次闹钟因进程被杀而丢失，
        // 也能在本次启动时把「下一次」重新挂上，防止定时任务链断。
        ScheduleManager.reschedule(this)

        val prev = RecordingState.state.value
        RecordingState.replace(
            RecordingState.Snapshot(
                recording = true,
                message = "正在启动录音…",
                outputRoot = PartRecovery.outputRoot(this).absolutePath,
                format = cfg.format.label,
                uploadEnabled = prev.uploadEnabled,
                uploadReady = prev.uploadReady,
                uploadPending = prev.uploadPending,
                uploadDone = prev.uploadDone,
                uploadSkipped = prev.uploadSkipped,
                uploadMessage = prev.uploadMessage,
                lastUploadError = prev.lastUploadError,
                recoveredFiles = prev.recoveredFiles,
                smartSceneEnabled = cfg.vadSmartScene && cfg.vadEnabled,
                smartFreqEnabled = cfg.vadSmartFreq && cfg.vadEnabled,
                charging = isCharging
            )
        )

        // 状态已置为「录音中」，主动通知控制栏磁贴切到点亮图标
        // （从通知 / 桌面快捷方式 / 主界面启动时也要同步，不只靠磁贴点击）
        RecordTileService.requestUpdate(this)
        recordThread = Thread({ recordLoop() }, "vad-record").also { it.start() }
    }

    /**
     * 请求「静音点停止」：不在句子中间切断。主线程只置标志 + 兜底截止时间，
     * 真正收尾由录音线程在 `isSafeSplitPoint` 处执行（见 recordLoop 的安全点处理）。
     * 幂等：重复请求不叠加；已有请求则直接返回。
     */
    private fun requestStopAtSafePoint() {
        if (!running) {
            finish()
            return
        }
        if (stopRequested) return
        stopRequested = true
        stopDeadlineMs = SystemClock.elapsedRealtime() + SAFE_STOP_TIMEOUT_MS
        RecordingState.update { copy(message = "等待说完后自动停止…") }
        ensureStopWatchdog()
    }

    /** 请求「静音点切段」：录音线程在最近的安全点封口上一段、下一个人声帧开新文件。 */
    private fun requestSplitAtSafePoint() {
        if (!running) return
        splitRequested = true
    }

    /**
     * 停止看门狗：两条职责——
     *  1) 兜底时间到（一直说话等不到静音点）→ 强制 `running=false`，让录音线程退出；
     *  2) 之后最多再等 [STOP_WAIT_MS] 让 close/remux 收尾，超时仍 finish 让界面可操作。
     * 一旦录音线程在安全点主动收尾，会把 stopRequested 置回 false 并自行 finish；
     * 这里 join 到线程结束即可，重复 finish 是幂等的。
     */
    private fun ensureStopWatchdog() {
        val t = recordThread ?: return
        Thread({
            // 阶段一：等到兜底截止时间，或录音线程已把请求消费（stopRequested 复位）
            while (stopRequested && t.isAlive &&
                SystemClock.elapsedRealtime() < stopDeadlineMs
            ) {
                SystemClock.sleep(100)
            }
            if (stopRequested && t.isAlive) {
                Log.w(TAG, "等待静音点超时（${SAFE_STOP_TIMEOUT_MS}ms），强制停止")
                stopRequested = false
                running = false
            }
            // 阶段二：等收尾（close/remux），超时不让界面一直卡在 saving
            if (t.isAlive) {
                t.join(STOP_WAIT_MS)
                if (t.isAlive) {
                    Log.w(TAG, "收尾超时，直接结束服务；残留分片将在下次启动时恢复")
                }
            }
            finish()
        }, "vad-stop-watchdog").start()
    }

    /**
     * 立即停止（不经静音点）：仅用于数据已不保真的异常路径，例如 onTaskRemoved /
     * onDestroy——此时进程随时被杀，等静音点无意义，先同步落盘、由 PartRecovery 兜底。
     */
    private fun stopRecording() {
        running = false
        stopRequested = false
        splitRequested = false
        Prefs.setRecording(this, false)
        RecordingState.update { copy(message = "正在保存最后一段…（已录数据已安全落盘）") }
        val t = recordThread
        if (t == null || !t.isAlive) {
            finish()
            return
        }
        Thread({
            t.join(STOP_WAIT_MS)
            if (t.isAlive) {
                Log.w(TAG, "收尾超时，直接结束服务；残留分片将在下次启动时恢复")
            }
            finish()
        }, "vad-stop-watchdog").start()
    }

    /** 录音线程结束（或看门狗超时）后的统一收尾 */
    private fun finish() {
        running = false
        settleUiState()
        // 输出方式为「本机分享」时，本次录制已收尾，发一条汇总提醒把本段所有文件一起分享。
        // 用标记保证一次服务生命周期只发一次（finish 可能被看门狗/主循环重复触发）。
        if (!shareNoticePosted && Prefs.loadOutputMode(this) == Prefs.OUTPUT_SHARE) {
            shareNoticePosted = true
            ShareOutput.publishIfAny(this)
        }
        releaseWakeLock()
        unregisterChargingMonitor()
        abandonAudioFocus()
        // 用户主动/正常停止时清掉可能存在的「异常停止提醒」，避免与当前状态矛盾；
        // 落盘事件由 MainActivity 弹窗确认后清除，这里不碰（让它有机会告知）。
        runCatching {
            getSystemService(NotificationManager::class.java)
                .cancel(STOP_ALERT_NOTIFICATION_ID)
        }
        stopSelf()
    }

    /**
     * 把「未在录音」状态同步落盘并通知所有展示端，可在 onTaskRemoved / onDestroy /
     * finish / onStartCommand 复用，幂等。
     *
     * 磁贴的亮灭由 SystemUI 缓存，进程被强杀后不会自动复位，所以除了写
     * [Prefs.setRecording] 还必须主动 [RecordTileService.requestUpdate]；
     * 即使这次请求因进程将死而没送达，磁贴下次 onStartListening 也会按
     * [Prefs.isAlive] 的心跳超时自行熄灭。
     */
    private fun settleUiState() {
        Prefs.setRecording(this, false)
        // v1.16.3：录音彻底结束，清除长时挂起异常标记（磁贴/通知/主界面回归常态）
        Prefs.clearLongMute(this)
        RecordingState.update {
            copy(
                recording = false,
                speaking = false,
                currentDb = DB_FLOOR,
                suspendedDurationMs = 0L,
                longMuteActive = false,
                currentFileWallDurationMs = 0L,
                currentFileWrittenDurationMs = 0L,
                message = "已停止",
                smartSceneName = "",
                smartFreqLevel = 1,
                smartSilentSec = 0,
                smartSceneEnabled = false,
                smartFreqEnabled = false,
                charging = false
            )
        }
        RecordTileService.requestUpdate(this)
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    /**
     * 异常停止：除了清状态，还要落盘原因并发即时通知（v1.15）。
     * [reason] 让下次打开 App 的弹窗能说明「什么时间、什么原因停止」。
     */
    private fun fail(message: String, reason: StopEventStore.Reason = StopEventStore.Reason.MIC_ERROR) {
        Log.e(TAG, message)
        RecordingState.update { copy(message = message) }
        running = false
        Prefs.setRecording(this, false)
        alertStopped(reason, message)
    }

    // ---------------------------------------------------------------------
    // 录音主循环
    // ---------------------------------------------------------------------

    private fun recordLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        // 服务启动时再兜一次底（进程被 START_STICKY 拉起，Application 的恢复可能已跑过）
        runCatching { PartRecovery.recover(this) }

        val cfg = config
        val sampleRate = cfg.sampleRate
        val frameSamples = RecordingConfig.frameSamples(sampleRate)
        val checkpointMs = cfg.checkpointMinutes.coerceIn(
            RecordingConfig.CHECKPOINT_MIN_MIN, RecordingConfig.CHECKPOINT_MAX_MIN
        ) * 60_000L
        val params = EncoderParams(sampleRate, 1, cfg.bitRateKbps, frameSamples, checkpointMs)

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuf * 2, frameSamples * 2 * 4)

        val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US)
        val hmFmt = SimpleDateFormat("HHmm", Locale.US)
        val ext = cfg.format.extension
        /** 会话戳保证临时文件名跨进程重启也不撞车，PartRecovery 据此解析采样率 */
        val sessionTag = System.currentTimeMillis().toString()

        // 智能频率需要持有 SileroVad 引用，才能在运行期动态 setDecimation。
        // 用一个 data 包装一次构造结果，silero 取 val 快照，保证主循环里可智能转换。
        class VadBundle(val vad: SmartVad, val silero: SileroVad)
        val bundle: VadBundle? = if (cfg.vadEnabled) {
            runCatching {
                // 智能频率开启时从「标准档」起步，由 AdaptiveDecimation 逐级下调；
                // 固定档用运行期字段（主界面下拉可在录音中即时改），不再写死启动快照。
                val detector = SileroVad(
                    applicationContext,
                    if (cfg.vadSmartFreq) 1 else runtimeDecimation
                )
                VadBundle(
                    SmartVad(
                        sourceRate = sampleRate,
                        detector = detector,
                        threshold = cfg.vadThreshold,
                        minSpeechMs = cfg.vadMinSpeechMs,
                        hangoverMs = cfg.vadHangoverMs,
                        preRollMs = cfg.vadPreRollMs
                    ),
                    detector
                )
            }.onFailure {
                Log.e(TAG, "Silero VAD 初始化失败，降级为全量录制", it)
            }.getOrNull()
        } else null
        val vad: SmartVad? = bundle?.vad
        val silero: SileroVad? = bundle?.silero
        val vadUnavailable = cfg.vadEnabled && vad == null

        // 两个智能决策器：只在 VAD 可用时创建；运行期是否生效由 smartSceneOn/smartFreqOn 控制
        val adaptiveDecimation = if (vad != null && silero != null)
            AdaptiveDecimation(RecordingConfig.FRAME_MS) else null
        val sceneAdvisor = if (vad != null)
            SceneAdvisor(RecordingConfig.FRAME_MS) else null

        // ---- 切割阈值：两个条件各自计算硬上限；软上限 = 硬上限 - 提前窗口 ----
        val hardMs = cfg.splitMinutes.coerceAtLeast(1) * 60_000L
        val hardBytes = cfg.splitSizeMB.coerceAtLeast(1) * 1024L * 1024L
        val smart = cfg.smartSplitEnabled && vad != null && cfg.splitEnabled
        val windowMs = if (smart) {
            (cfg.splitSearchWindowSec.coerceIn(
                RecordingConfig.SPLIT_WINDOW_MIN_SEC,
                RecordingConfig.SPLIT_WINDOW_MAX_SEC
            ) * 1000L).coerceAtMost(hardMs / 2)
        } else 0L
        val softMs = (hardMs - windowMs).coerceAtLeast(1L)
        val bytesPerSec = if (cfg.format == OutputFormat.WAV) sampleRate * 2L
        else cfg.bitRateKbps.coerceAtLeast(1) * 125L
        val windowBytes = if (smart) {
            (bytesPerSec * windowMs / 1000L).coerceAtMost(hardBytes / 2)
        } else 0L
        val softBytes = (hardBytes - windowBytes).coerceAtLeast(1L)

        var recorder: AudioRecord? = null
        var encoder: AudioEncoder? = null
        var currentFile: File? = null
        var currentDir: File? = null
        var fileDayKey = ""
        var fileStartHm = ""
        var fileWrittenSamples = 0L
        var totalWrittenSamples = 0L
        var fileCount = 0
        var partSeq = 0
        var pendingStartWall = System.currentTimeMillis()
        var displayName = "—"
        var lastCompletedName = ""
        var armed = false
        var silentRun = 0

        // ---- 时间播报：本次录音「会话级」状态，刻意不复用 silentRun ----
        // 触发 A：本次录音首次真正有音频落盘（开头一直静音就一直不播）；
        // 触发 B：之后连续「无写入」达到阈值，下一次有人声落盘时再播一次。
        // lastWriteRealtime 是独立单调时钟，只在真正写入时刷新、静音期不刷新，
        // 因此 (now - lastWriteRealtime) 就是连续无落盘的真实时长；
        // silentRun 会被 openNewFile / 切割归零，语义完全不同，不能拿来代替。
        val announceCfg = AnnounceSettings.load(this)
        val announceSilenceMs = announceCfg.silenceMinutes * 60_000L
        var announcedOnce = false
        var lastWriteRealtime = 0L
        /** 播报刚写入后的一小段时间内不执行切割，避免播报被切成两半 */
        var announceGuardUntil = 0L

        val startedAt = SystemClock.elapsedRealtime()
        /**
         * 会话起始墙钟（毫秒）：与 [startedAt] 是同一时刻的两种时钟。
         * elapsedRealtime 不受系统时间调整影响、用于算时长；这里单独留一份
         * 墙钟时间戳，专门给界面显示「从 yyyyMMdd_HHmm 开始录制」。
         */
        val sessionStartWall = System.currentTimeMillis()
        /**
         * 当前分段起点（单调时钟）。第一段直接取会话起点 [startedAt]：
         * 只有一段时「本段录制时长」必须与「总计录制时长」完全相等，
         * 旧版从 openNewFile()（首个人声真正落盘时）起算，会漏掉启动
         * AudioRecord 与开头静音的 1~2 秒，导致本段总比总计少 2 秒。
         * 每次切割后重置为切割时刻；VAD 静音期尚未建新文件也照常计时。
         */
        var segmentStartRealtime = startedAt
        /** 分段起点时的累计写入样本数：本段保存时长 = 总样本 - 该基线 */
        var segmentStartWrittenSamples = 0L
        var lastUiUpdate = 0L
        var lastNotifyUpdate = 0L
        /** 跨进程活性心跳的节流时钟：与 UI 刷新解耦，固定 5 秒同步写一次盘 */
        var lastHeartbeatUpdate = 0L
        var lastSync = 0L
        var lastChargingCheck = 0L
        var smoothedDb = DB_FLOOR

        // ---- 麦克风掐断检测与自恢复（v1.14.4）----
        /** 连续「精确全 0」PCM 的累计毫秒；正常底噪环境恒为 0 */
        var zeroPcmMs = 0L
        /** 连续读到「有效音频」（非全 0）的累计毫秒，用于判定音频焦点标志是否过时 */
        var validAudioMs = 0L
        /** 连续 read<=0（错误码/空读）的累计毫秒：被别的 App 抢占麦克风时 AudioRecord
         *  常返回负值错误码而非全 0，旧版会当空读 fail 停录，这里纳入统一挂起恢复。 */
        var readErrorMs = 0L
        /** 本轮挂起的原因（供状态文案与事件落盘）；null=非挂起 */
        var muteReason: StopEventStore.Reason? = null
        /** 麦克风是否已被判定为「不可用挂起」；挂起期不计时、周期性尝试恢复 */
        var micMuted = false
        /** 本次掐断开始时刻（elapsedRealtime），用于累计挂起时长 */
        var muteStartedAt = 0L
        /** 累计挂起时长（毫秒）：墙钟时长扣除它，才是真实录制时长 */
        var suspendedMs = 0L
        /** 本段起点时的累计挂起时长：本段时长扣除 = suspendedMs - 本值 */
        var segmentSuspendedBaseline = 0L
        /** 上次重建 AudioRecord 的时刻（elapsedRealtime），控制重试频率 */
        var lastMicRecoverAt = 0L

        // ---- v1.16.3：长时间挂起的告警 / 分段 / 落盘状态 ----
        /** 本次挂起是否已越过 LONG_MUTE_ALERT_MS 并做过告警+封口（每次进入挂起重置） */
        var longMuteAlerted = false
        /** 本次长时挂起的起点墙钟（用于 Prefs 标记与事件详情）；仅在越过阈值时赋值 */
        var longMuteSinceWall: Long
        /** 长时挂起已封口过文件：恢复时据此开新段（避免长挂起前后音频挤在同一文件） */
        var longMuteSplitDone = false
        /**
         * 截至 [at] 的累计挂起时长：已结算的 [suspendedMs] + 本次尚未结算的挂起段。
         * 掐断只有读到有效音频才结算，期间 UI 仍需实时扣时长，故这里补上进行中的一段。
         */
        fun suspendedSoFar(at: Long): Long =
            suspendedMs + if (micMuted) (at - muteStartedAt).coerceAtLeast(0L) else 0L

        /**
         * 判定并进入「麦克风不可用挂起」。三个信号（全 0 / read 错误 / 焦点丢失）
         * 都可能触发；首次进入时定位原因、回退起点（检测延迟也不计时）并落盘事件。
         * 返回本次是否新进入。
         */
        fun maybeEnterMuted(now: Long): Boolean {
            if (micMuted) return false
            val reason = when {
                audioFocusLost || readErrorMs >= MIC_MUTE_DETECT_MS ->
                    StopEventStore.Reason.MIC_PREEMPTED
                else -> StopEventStore.Reason.MIC_MUTED
            }
            val backMs = maxOf(zeroPcmMs, readErrorMs)
            micMuted = true
            muteReason = reason
            muteStartedAt = now - backMs
            // v1.16.3：新的一轮挂起，重置长时挂起告警/分段状态
            longMuteAlerted = false
            longMuteSinceWall = 0L
            longMuteSplitDone = false
            // 挂起是可恢复的：这里刻意**不落盘**停止事件。短暂抢占 / 后台静音通常几秒内
            // 就恢复，若此刻写入原因，随后即便完全恢复也会在下次打开时误报一次
            // 「录音被中断」（v1.15.1 用户遇到的正是这种误导，且原因还会被覆盖安装
            // 等真正的中断覆盖不及时）。真正的中断由 fail()（采集放弃）落盘；
            // 这期间进程被杀则由覆盖安装接收器 / onTaskRemoved / 心跳超时兜底
            // 落盘各自准确的原因。muteReason 仍保留，供 UI 实时显示"等待归还"。
            Log.w(TAG, "麦克风不可用($reason, 回退${backMs}ms)，进入挂起并尝试重建采集")
            return true
        }

        /** 重建 AudioRecord 恢复采集通路；返回是否拿到已初始化的实例。 */
        fun rebuildMic(): Boolean {
            val ok = runCatching {
                recorder?.stop()
                recorder?.release()
                val r = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    r.startRecording()
                    recorder = r
                    true
                } else {
                    r.release()
                    false
                }
            }.getOrDefault(false)
            if (!ok) Log.w(TAG, "麦克风重建未完成，${MIC_RECOVER_RETRY_MS}ms 后重试")
            return ok
        }

        // 日期只在跨天（或系统时间被回拨）时重算一次；
        // 旧版每 20ms 就 SimpleDateFormat.format(Date) 一次，是纯粹的空转。
        val initBounds = dayBounds(System.currentTimeMillis())
        var dayStartMs = initBounds[0]
        var dayEndMs = initBounds[1]
        var cachedDayKey = dayFmt.format(Date(System.currentTimeMillis()))

        /**
         * 编码器 close() 完成后，把所有输出文件重命名为「开始-结束」正式名，
         * 复制到自定义保存位置，并交给 IMA 上传队列。
         * 正常只有 1 个文件；M4A 分片合并失败兜底时会有多个完整分片，一个都不能漏。
         */
        /** 正式文件名标记：开启人声检测时加 _VAD 后缀，与离线 VAD 产物命名保持一致 */
        val nameVadTag = if (cfg.vadEnabled) RecordingConfig.VAD_NAME_SUFFIX else ""

        fun closeCurrent(endWall: Long) {
            val enc = encoder
            val f = currentFile
            val dir = currentDir
            if (enc != null) runCatching { enc.close() }
            val extras = enc?.extraCompletedFiles() ?: emptyList()
            encoder = null
            currentFile = null
            currentDir = null
            if (dir == null) return

            val produced = ArrayList<File>()
            if (f != null && f.isFile) produced += f
            produced += extras.filter { it.isFile }
            // v1.15.1：只要本次封口真的产出了文件，就把「最后保存到的墙钟时刻」落盘。
            // 这样异常停止 / 强杀 / 覆盖安装后，下次打开 App 能明确告诉用户
            // 「上次录音最后保存到几点」，而不是含糊的「当前未恢复录音」。
            if (produced.isNotEmpty()) Prefs.setLastSavedWall(this@RecordingService, endWall)

            val base = "${fileDayKey}_${fileStartHm}-${hmFmt.format(Date(endWall))}$nameVadTag"
            val audioMs = fileWrittenSamples * 1000L / sampleRate
            var index = 0
            for (src in produced) {
                index++
                val suffix = if (produced.size == 1) "" else "-$index"
                var target = File(dir, "$base$suffix.$ext")
                var n = 2
                while (target.exists() && n < 1000) {
                    target = File(dir, "$base$suffix-$n.$ext")
                    n++
                }
                if (!runCatching { src.renameTo(target) }.getOrDefault(false)) {
                    Log.w(TAG, "重命名失败，保留原文件：${src.name}")
                    continue
                }
                if (index == 1) {
                    lastCompletedName = target.name
                    RecordingState.update { copy(lastFileName = target.name) }
                }
                Log.i(TAG, "分段完成：${target.name}")
                val durMs = if (produced.size == 1) audioMs else 0L
                // 配置了自定义保存位置：复制到 <根>/yyyyMMdd/，成功后再删除本地副本，
                // 做到「只在设置的位置保存」，不再双份占用空间。
                val safUri = if (ExternalStore.isConfigured(this@RecordingService)) {
                    runCatching {
                        ExternalStore.copyCompleted(this@RecordingService, target, fileDayKey)
                    }.getOrNull()
                } else null
                // 输出方式：ima=上传知识库 / share=登记待本机分享 / off=仅本地保存
                val outputMode = Prefs.loadOutputMode(this@RecordingService)
                if (safUri != null) {
                    val name = target.name
                    val size = target.length()
                    val removed = runCatching { target.delete() }.getOrDefault(false)
                    if (!removed) Log.w(TAG, "本地副本删除失败，仍保留：$name")
                    // 只有重命名成功（编码器已正常 close、文件完整）才进入输出流程
                    when (outputMode) {
                        Prefs.OUTPUT_SHARE -> runCatching {
                            ShareOutput.collectUri(this@RecordingService, safUri, name)
                        }
                        Prefs.OUTPUT_IMA -> runCatching {
                            ImaUploader.onFileCompleted(this@RecordingService, safUri, name, size, durMs)
                        }
                        // off：仅本地保存，什么都不做
                    }
                } else {
                    // 没配置自定义位置，或复制失败：保留本地文件（绝不丢数据）
                    when (outputMode) {
                        Prefs.OUTPUT_SHARE -> runCatching {
                            ShareOutput.collect(this@RecordingService, target)
                        }
                        Prefs.OUTPUT_IMA -> runCatching {
                            ImaUploader.onFileCompleted(this@RecordingService, target, durMs)
                        }
                    }
                }
            }
        }

        /** 只在真正要写音频时创建文件，长时间静音不会产生空文件 */
        fun openNewFile(startWall: Long): Boolean {
            val day = dayFmt.format(Date(startWall))
            val hm = hmFmt.format(Date(startWall))
            val dir = File(PartRecovery.outputRoot(this), day)
            if (!dir.exists() && !dir.mkdirs()) return false
            partSeq++
            // 名字里带会话戳与采样率，供 PartRecovery 在崩溃后正确恢复 WAV 头
            val mark = if (cfg.vadEnabled) RecordingConfig.VAD_TEMP_MARK
            else RecordingConfig.RAW_TEMP_MARK
            val f = File(
                dir,
                "${day}_${hm}-REC-$sessionTag-$partSeq-$mark-$sampleRate.$ext$PART_SUFFIX"
            )
            encoder = Encoders.create(cfg.format).apply { start(f, params) }
            currentFile = f
            currentDir = dir
            fileDayKey = day
            fileStartHm = hm
            fileWrittenSamples = 0L
            fileCount++
            displayName = "${day}_${hm}-录制中.$ext"
            armed = false
            silentRun = 0
            return true
        }

        /**
         * 把任意长度 PCM 按「采集帧大小」分块写入编码器，返回实际写入样本数。
         *
         * v1.12.1 修复：M4A 的 MediaCodec 输入缓冲容量被 KEY_MAX_INPUT_SIZE =
         * frameSamples*2 限死（16kHz 下仅 640 字节），MP3 的 LAME 输出缓冲同样
         * 按单帧设计。v1.12 的时间播报把整段 3~4 秒（5~6 万样本 / 10 万+字节）
         * 一次性 write，会 BufferOverflow / native 越界；异常冒到 recordLoop 的
         * catch 会直接停掉整段录音，表现即「一有人声就停止录制」。
         * 分块后每块与正常采集帧同尺寸，三种编码器都走原本已验证的安全路径。
         */
        fun writePcm(pcm: ShortArray): Int {
            val enc = encoder ?: return 0
            var off = 0
            while (off < pcm.size) {
                val n = minOf(frameSamples, pcm.size - off)
                val block = if (off == 0 && n == pcm.size) pcm
                else pcm.copyOfRange(off, off + n)
                enc.write(block, n)
                off += n
            }
            return off
        }

        try {
            recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (recorder!!.state != AudioRecord.STATE_INITIALIZED) {
                fail("AudioRecord 初始化失败（${sampleRate}Hz 可能不被设备支持）")
                return
            }
            recorder!!.startRecording()

            val frame = ShortArray(frameSamples)

            while (running) {
                // v1.14.4：循环内可能因麦克风掐断而重建 recorder，故每轮取一次快照；
                // 下一轮自然拿到重建后的新实例。
                val currentRecorder = recorder
                if (currentRecorder == null) {
                    fail("录音器不可用，已停止录音")
                    break
                }
                val read = currentRecorder.read(frame, 0, frameSamples)
                if (read <= 0) {
                    if (read < 0) Log.w(TAG, "AudioRecord.read 返回 $read（麦克风可能被占用/失效）")
                    // v1.15：read 返回负值错误码是「被别的 App 抢占麦克风」的典型特征
                    // （来电/录像/语音消息）。旧版累计 10 次就 fail 停录，导致被抢占后
                    // 直接停止、再也不恢复。现在纳入统一的「不可用挂起 + 周期重建」：
                    // 累计到阈值即在下方检测块进入挂起，等焦点归还 / 重建成功自动续录。
                    readErrorMs += RecordingConfig.FRAME_MS.toLong()
                    // 彻底失效兜底：连续错误超过 30 秒仍未恢复，才真正停止并告知用户，
                    // 避免无限静默挂起让用户以为还在录。这个阈值远大于正常抢占时长。
                    if (readErrorMs >= MIC_GIVE_UP_MS) {
                        fail(
                            "麦克风持续不可用，已停止录音（read=$read，已等待 ${readErrorMs / 1000}s）",
                            StopEventStore.Reason.MIC_PREEMPTED
                        )
                        break
                    }
                    // read<=0 也必须进入挂起并重建——这里在电平计算之前、拿不到下方
                    // 的 now，用独立的墙钟。否则来电/录像（read 负值）永远进不了恢复流程。
                    val errNow = SystemClock.elapsedRealtime()
                    val enteredErr = (readErrorMs >= MIC_MUTE_DETECT_MS || audioFocusLost) &&
                            maybeEnterMuted(errNow)
                    val shouldRecoverErr = micMuted &&
                            (errNow - lastMicRecoverAt) >= MIC_RECOVER_RETRY_MS
                    if (enteredErr || shouldRecoverErr) {
                        lastMicRecoverAt = errNow
                        rebuildMic()
                    }
                    // v1.16.1：这个分支的 continue 会跳过循环末尾的 UI 刷新块，
                    // 麦克风被抢占期间界面时间冻结、状态不更新，看起来像程序卡死
                    // （但服务仍活着，所以能停止、能保存 —— 正是用户描述的现象）。
                    // 挂起期间补一次轻量刷新，明确显示「等待恢复」，不再假死。
                    if (errNow - lastUiUpdate >= UI_UPDATE_INTERVAL_MS) {
                        lastUiUpdate = errNow
                        val susp = suspendedSoFar(errNow)
                        val shownWall = (errNow - startedAt - susp).coerceAtLeast(0L)
                        val shownSeg = (errNow - segmentStartRealtime -
                                (susp - segmentSuspendedBaseline)).coerceAtLeast(0L)
                        RecordingState.update {
                            copy(
                                wallDurationMs = shownWall,
                                currentFileWallDurationMs = shownSeg,
                                message = if (audioFocusLost)
                                    "麦克风被其它应用占用 · 等待归还后自动续录（此段不计时）"
                                else
                                    "麦克风读取异常 · 正在自动恢复（此段不计时）"
                            )
                        }
                    }
                    SystemClock.sleep(RecordingConfig.FRAME_MS.toLong())
                    continue
                }
                readErrorMs = 0L

                val now = SystemClock.elapsedRealtime()
                val wallNow = System.currentTimeMillis()
                // 只在跨天或系统时间回拨时重算日期（精确边界，兼容夏令时），
                // 其余帧直接复用缓存，避免每 20ms 一次 Date + SimpleDateFormat
                val todayKey = if (wallNow >= dayEndMs || wallNow < dayStartMs) {
                    val b = dayBounds(wallNow)
                    dayStartMs = b[0]
                    dayEndMs = b[1]
                    cachedDayKey = dayFmt.format(Date(wallNow))
                    cachedDayKey
                } else {
                    cachedDayKey
                }

                // ---- 实时输入电平：RMS -> dBFS ----
                var sumSq = 0L
                for (i in 0 until read) {
                    val v = frame[i].toInt()
                    sumSq += v.toLong() * v
                }
                // v1.14.4：精确全 0 = 系统把麦克风掐断/静音的典型特征。
                // 真实麦克风即使安静也有量化底噪，sumSq 不会恒为 0。
                if (sumSq == 0L) {
                    zeroPcmMs += RecordingConfig.FRAME_MS.toLong()
                    validAudioMs = 0L
                } else {
                    zeroPcmMs = 0L
                    validAudioMs += RecordingConfig.FRAME_MS.toLong()

                    // v1.16.1 修复「进入程序时间卡死」：部分 ROM 退到后台时撤销音频焦点
                    // 却不回调 AUDIOFOCUS_GAIN，audioFocusLost 便永远为 true。旧版要求
                    // 「有效音频 + 焦点已归还」才解除挂起，于是挂起永不结束；
                    // 而挂起期 wallMs = now - startedAt - (now - muteStartedAt) 恒为定值，
                    // UI 时长就此冻结（但服务仍活着，能停止、能保存，正是用户描述的现象）。
                    // 现在：连续读到足够久的有效音频，即认定焦点标志已过时并复位，
                    // 以「麦克风真实在读数据」为准解除挂起。真被抢占时 read 为负/全 0，
                    // 不会累计有效音频，故不会误解除。
                    if (audioFocusLost && validAudioMs >= FOCUS_STALE_AUDIO_MS) {
                        audioFocusLost = false
                        Log.i(TAG, "连续 ${validAudioMs}ms 有效音频，判定音频焦点标志过时并复位")
                    }
                    // 读到有效音频 + 音频焦点已归还 = 麦克风确实恢复，结算挂起时长。
                    if (micMuted && !audioFocusLost) {
                        suspendedMs += (now - muteStartedAt).coerceAtLeast(0L)
                        // v1.16.3：长时挂起恢复——清除异常标记，磁贴/通知/主界面回到常态；
                        // 若之前已在挂起起点封口过，则把「本段」基准移到此刻，恢复后的
                        // 音频进入一个全新文件（下一帧 framesToWrite 到来时 openNewFile）。
                        if (longMuteAlerted) {
                            val recoverWall = System.currentTimeMillis()
                            Prefs.clearLongMute(this@RecordingService)
                            if (longMuteSplitDone) {
                                segmentStartRealtime = now
                                segmentSuspendedBaseline = suspendedSoFar(now)
                                segmentStartWrittenSamples = totalWrittenSamples
                                pendingStartWall = recoverWall
                                displayName = "—"
                                armed = false
                                silentRun = 0
                            }
                            Log.i(TAG, "长时挂起已恢复，累计挂起 ${suspendedMs}ms，清除异常标记并开新段")
                        }
                        micMuted = false
                        muteReason = null
                        muteStartedAt = 0L
                        Log.i(TAG, "麦克风已恢复采集，累计挂起 ${suspendedMs}ms 已从录制时长扣除")
                    }
                }
                val rms = sqrt(sumSq.toDouble() / read)
                val instDb = if (rms > 0.0) {
                    (20.0 * log10(rms / 32768.0)).toFloat()
                } else DB_FLOOR
                smoothedDb = if (instDb > smoothedDb) {
                    0.5f * instDb + 0.5f * smoothedDb
                } else {
                    0.12f * instDb + 0.88f * smoothedDb
                }
                val levelDb = smoothedDb.coerceIn(DB_FLOOR, 0f)

                // ---- VAD：返回本次应写入的帧；空列表 = 静音/噪声，直接丢弃 ----
                val framesToWrite: List<ShortArray> =
                    if (vad != null) vad.process(frame, read) else listOf(frame.copyOf(read))

                // ---- 智能频率（省电）：静音阶梯降频 + 电平哨兵唤醒；充电时不降频 ----
                // setDecimation 仅改变「下一帧」的推理节拍，本帧已判定完毕、不受影响，
                // 也不触碰写入/切割，所以频率档可在录音中即时切换而绝不切断语音。
                // 哨兵输入用平滑电平 levelDb（而非瞬时 instDb）+ 本帧人声概率，避免纯底噪
                // 的随机尖峰被误当成「字头」而反复清零静音计时（详见 AdaptiveDecimation）。
                if (adaptiveDecimation != null && silero != null) {
                    val level = if (smartFreqOn) {
                        adaptiveDecimation.next(
                            levelDb,
                            vad?.lastProbability ?: 0f,
                            vad?.isSpeaking == true,
                            isCharging
                        )
                    } else {
                        runtimeDecimation
                    }
                    if (smartFreqOn && level == AdaptiveDecimation.LEVEL_SLEEP) {
                        // 睡眠档：一次 LSTM 都不跑，只留每帧本就算好的电平哨兵。
                        // 下一帧只要能量有抬升，AdaptiveDecimation 会先退回 1/3 或 1 档，
                        // 走 else 分支 setSleeping(false) + setDecimation(1) 立即唤醒并重置窗口。
                        silero.setSleeping(true)
                    } else {
                        silero.setSleeping(false)
                        silero.setDecimation(level)
                    }
                }

                // ---- 场景档：固定参数 / 智能切换都只在「安全点」提交 ----
                // SmartVad 的四个参数是状态机正在用的水位，半句话中间改会切句/丢字，
                // 所以统一以 vad.isSafeSplitPoint 为闸门，保证不切断当前这句话。
                if (vad != null) {
                    val pending = pendingVadParams
                    if (pending != null && vad.isSafeSplitPoint) {
                        vad.reconfigure(
                            pending.threshold, pending.minSpeechMs,
                            pending.hangoverMs, pending.preRollMs
                        )
                        pendingVadParams = null
                    }
                    if (sceneAdvisor != null) {
                        // 从固定场景切回智能：在安全点重置顾问，让它重新接管参数
                        if (sceneResetPending && vad.isSafeSplitPoint) {
                            sceneAdvisor.reset()
                            sceneResetPending = false
                        }
                        if (smartSceneOn) {
                            sceneAdvisor.observe(
                                levelDb, vad.lastProbability, vad.isSpeaking, now
                            )
                            val preset = sceneAdvisor.poll(vad.isSafeSplitPoint, now)
                            if (preset != null) {
                                vad.reconfigure(
                                    preset.threshold, preset.minSpeechMs,
                                    preset.hangoverMs, preset.preRollMs
                                )
                            }
                        }
                    }
                }

                if (framesToWrite.isNotEmpty()) {
                    if (encoder == null) {
                        // pendingStartWall 落在今天 0 点之前（跨天静音）就重置，
                        // 用时间戳判断，避免 SimpleDateFormat
                        if (pendingStartWall < dayStartMs) {
                            pendingStartWall = wallNow
                        }
                        if (!openNewFile(pendingStartWall)) {
                            fail("无法创建录音目录")
                            break
                        }
                    }
                    // ---- 时间播报：在「本批人声帧」之前插入「现在 X 点 Y 分」 ----
                    // 触发 A：本次录音第一次真正有音频要落盘（开头一直静音就一直不播）；
                    // 触发 B：之后连续无写入达到阈值，下一次有人声落盘时再播一次。
                    // 播报 PCM 与随后的人声都经 writePcm 分块顺序写入，音频流即
                    // 「播报 → 人声」连续：不外放、不被麦克风二次录入、不打断被录的人、
                    // 不丢任何人声；WAV/MP3/M4A 走同一路径。播报如实计入时长统计。
                    // **播报是增强功能：任何失败都只跳过播报，绝不终止录音主流程。**
                    if (announceCfg.enabled) {
                        val firstWrite = !announcedOnce
                        val afterSilence = announcedOnce && lastWriteRealtime > 0L &&
                                (now - lastWriteRealtime) >= announceSilenceMs
                        if (firstWrite || afterSilence) {
                            val written = runCatching {
                                val pcm = TimeAnnouncer.buildNow(this, sampleRate)
                                if (pcm == null || pcm.isEmpty()) 0 else writePcm(pcm)
                            }.onFailure {
                                Log.w(TAG, "时间播报跳过（不影响录音）", it)
                            }.getOrDefault(0)
                            if (written > 0) {
                                fileWrittenSamples += written
                                totalWrittenSamples += written
                                // 播报刚落盘的这几帧不执行切割，避免把播报切成两半
                                announceGuardUntil = now + written * 1000L / sampleRate + 500L
                            }
                            announcedOnce = true
                        }
                        // 只要有写入就刷新「最后写入」时钟；静音期本分支不进入，
                        // 时钟停在上次值，累计出的正是连续无落盘时长。
                        lastWriteRealtime = now
                    }

                    for (chunk in framesToWrite) {
                        val written = writePcm(chunk)
                        fileWrittenSamples += written
                        totalWrittenSamples += written
                    }
                    silentRun = 0
                } else {
                    silentRun = if (vad == null || vad.isSafeSplitPoint) silentRun + 1 else 0
                }

                // ---- 麦克风不可用检测与自恢复（v1.14.4 全 0 + v1.15 抢占）----
                // 三种信号都会走到这里：
                //  1) 连续精确全 0（zeroPcmMs）：锁屏后 ROM 静音麦克风，read>0 但样本全 0；
                //  2) 连续 read<=0（readErrorMs）：来电/录像等别的 App 抢占，AudioRecord 报错误码；
                //  3) audioFocusLost：音频焦点被别的 App 抢走（比 read 错误更早的信号）。
                // 任一命中即进入「不可用挂起」：不计时、状态行提示原因、周期性重建 AudioRecord，
                // 等信号全清后自动续录——从根上避免"被抢占就直接停录、再也不恢复"。
                // （zeroPcmMs / readErrorMs 累计与恢复结算在上方电平与 read 处完成）
                val mutedByZero = zeroPcmMs >= MIC_MUTE_DETECT_MS
                val enteredHere = (!micMuted &&
                        (mutedByZero || readErrorMs >= MIC_MUTE_DETECT_MS || audioFocusLost)) &&
                        maybeEnterMuted(now)
                // 挂起中：距上次重建达间隔即重试
                val shouldRecover = micMuted &&
                        (now - lastMicRecoverAt) >= MIC_RECOVER_RETRY_MS
                if (enteredHere || shouldRecover) {
                    lastMicRecoverAt = now
                    rebuildMic()
                    // 本帧不应写入：不可用帧已被 VAD 丢弃，重建后从下一帧重新读
                }

                // ---- v1.16.3：长时间挂起 → 落盘事件 + 封口分段 + 异常态标记 ----
                // 仅越过阈值后的第一帧执行（longMuteAlerted 防重入）。落盘的 MIC_LONG_MUTE
                // 事件供下次打开 App 弹窗告知「漏录了多久」；封口当前段，使挂起前的音频
                // 成为独立文件，恢复后另起新段，避免相隔数小时的音频挤在同一文件里。
                if (micMuted && !longMuteAlerted &&
                    (now - muteStartedAt) >= LONG_MUTE_ALERT_MS
                ) {
                    longMuteAlerted = true
                    longMuteSinceWall = wallNow - (now - muteStartedAt).coerceAtLeast(0L)
                    val lostMs = now - muteStartedAt
                    val reasonLabel = when (muteReason) {
                        StopEventStore.Reason.MIC_PREEMPTED -> "被其它应用占用"
                        else -> "在后台被暂停"
                    }
                    // 落盘「长时间不可用」事件，下次打开 App 明确告知漏录时长
                    StopEventStore.note(
                        this, StopEventStore.Reason.MIC_LONG_MUTE,
                        "麦克风${reasonLabel}，约 ${FormatUtil.duration(lostMs)} 未录到声音；" +
                            "已自动分段，恢复后继续录音"
                    )
                    // 跨进程异常态标记（磁贴 / 通知 / 主界面共用）
                    Prefs.setLongMute(
                        this, longMuteSinceWall,
                        (muteReason ?: StopEventStore.Reason.MIC_MUTED).name
                    )
                    // 封口当前段：挂起前音频独立成文件；恢复后由上面的恢复块开新段
                    if (encoder != null) {
                        closeCurrent(wallNow)
                        longMuteSplitDone = true
                        displayName = "—"
                        armed = false
                        silentRun = 0
                        Log.w(TAG, "麦克风长时间不可用（${FormatUtil.duration(lostMs)}），" +
                            "已落盘事件并封口当前段")
                    } else {
                        Log.w(TAG, "麦克风长时间不可用（${FormatUtil.duration(lostMs)}），已落盘事件")
                    }
                }

                // ---- 周期性固化：进程此刻被杀，已写数据也已在磁盘上且可播放 ----
                if (now - lastSync >= SYNC_INTERVAL_MS) {
                    lastSync = now
                    runCatching { encoder?.sync() }
                }
                // 充电兜底：插拔广播已负责「即时」，这里只做「最终一致」，
                // 60 秒一次足够纠正个别 ROM 漏发广播 / 注册失败，避免每 5 秒一次 Binder 读。
                if (now - lastChargingCheck >= CHARGING_CHECK_INTERVAL_MS) {
                    lastChargingCheck = now
                    isCharging = readChargingNow()
                }

                // ---- 静音安全点：定时切段 / 静音点停止的唯一执行闸门 ----
                // 复用 VAD 状态机的 SILENCE 态（与场景改参、智能切割同一判据），
                // 保证绝不切断正在说的话。VAD 关闭=全量录制，没有「句子」概念，
                // 也就不存在切断语音的问题，任意帧都算安全点（否则 silentRun 恒为 0
                // 会让停止一直等到兜底超时）。播报保护期内不操作，避免切开播报。
                val atSafePoint = now >= announceGuardUntil &&
                        if (vad == null) true
                        else vad.isSafeSplitPoint && silentRun >= SAFE_SILENCE_FRAMES
                if (atSafePoint) {
                    // 同刻 STOP+SPLIT：先切段封口上一段，再走停止；两段数据都不丢。
                    if (splitRequested) {
                        splitRequested = false
                        if (encoder != null) {
                            closeCurrent(wallNow)
                            segmentStartRealtime = now
                            segmentSuspendedBaseline = suspendedSoFar(now)
                            segmentStartWrittenSamples = totalWrittenSamples
                            pendingStartWall = wallNow
                            displayName = "—"
                            armed = false
                            silentRun = 0
                        }
                        // 无活动文件（还没人声落盘）时切段是空操作：没有「上一段」可封口
                    }
                    if (stopRequested) {
                        stopRequested = false
                        // 直接置 running=false 让主循环下一轮退出，finally 里 closeCurrent
                        // 把最后一段（可能刚被切段封口、或无活动文件）安全落盘。
                        // 不清 Prefs / 不 finish：统一交给 finally→finish 收尾，避免竞态。
                        running = false
                        break
                    }
                }

                // ---- 切割判定：只看「实际写入的音频时长 / 输出字节数」----
                if (encoder != null) {
                    val writtenMs = fileWrittenSamples * 1000L / sampleRate
                    val bytes = encoder?.bytesWritten() ?: 0L
                    val byDurationSoft = cfg.splitByDuration && writtenMs >= softMs
                    val bySizeSoft = cfg.splitBySize && bytes >= softBytes
                    val byDurationHard = cfg.splitByDuration && writtenMs >= hardMs
                    val bySizeHard = cfg.splitBySize && bytes >= hardBytes
                    val reachedSoft = byDurationSoft || bySizeSoft
                    val reachedHard = byDurationHard || bySizeHard
                    if (reachedSoft) armed = true

                    val dateChanged = todayKey != fileDayKey
                    val wavOverLimit = cfg.format == OutputFormat.WAV && bytes > WAV_SAFE_LIMIT
                    val smartCut = smart && armed && silentRun >= SAFE_SILENCE_FRAMES
                    val mustCut = reachedHard || dateChanged || wavOverLimit
                    if ((smartCut || mustCut) && now >= announceGuardUntil) {
                        closeCurrent(wallNow)
                        // 新分段从此刻起算；此后即便 VAD 静音期还没建新文件，
                        // 「本段录制」也持续、「本段保存」保持 0，前面各段一律不计入。
                        segmentStartRealtime = now
                        segmentSuspendedBaseline = suspendedSoFar(now)
                        segmentStartWrittenSamples = totalWrittenSamples
                        pendingStartWall = wallNow
                        displayName = "—"
                        armed = false
                        silentRun = 0
                    }
                } else if (pendingStartWall < dayStartMs) {
                    // 无活动文件的静音期间，pendingStartWall 跨天则重置（每帧路径，
                    // 这里绝不能调用 SimpleDateFormat）
                    pendingStartWall = wallNow
                }

                // ---- 节流刷新界面 ----
                // 界面可见时 150ms 保证分贝动画流畅；息屏/退后台后没有订阅者，
                // 降到 1s 只维持状态新鲜，避免 7×24 每 150ms 全量重建一次 UI。
                val uiInterval = if (RecordingState.hasObservers) {
                    UI_UPDATE_INTERVAL_MS
                } else {
                    UI_IDLE_INTERVAL_MS
                }
                if (now - lastUiUpdate >= uiInterval) {
                    lastUiUpdate = now
                    val bytes = encoder?.bytesWritten() ?: 0L
                    val writtenMs = totalWrittenSamples * 1000L / sampleRate
                    // v1.14.4：墙钟时长扣除「麦克风被后台掐断」的挂起期，
                    // 否则用户锁屏回来会看到「时长涨了一大截却全是静音」。
                    val suspended = suspendedSoFar(now)
                    val wallMs = (now - startedAt - suspended).coerceAtLeast(0L)
                    // 「本段」= 从最后一个分段起点算起，前面已分割保存的一律不计入。
                    // 墙钟含静音，写入只算 VAD 保留的人声；第一段起点即会话起点、
                    // 且挂起基准同为 0，因此只有一段时本段与总计严格相等。
                    val currentWallMs =
                        (now - segmentStartRealtime - (suspended - segmentSuspendedBaseline))
                            .coerceAtLeast(0L)
                    val currentWrittenMs =
                        (totalWrittenSamples - segmentStartWrittenSamples)
                            .coerceAtLeast(0L) * 1000L / sampleRate
                    val speakingNow = vad?.isSpeaking ?: true
                    val rawVoice = vad?.lastRawVoice == true
                    val probText = vad?.let {
                        " · 人声 ${(it.lastProbability * 100).toInt()}%"
                    } ?: ""

                    RecordingState.update {
                        copy(
                            speaking = speakingNow,
                            currentFileName = displayName,
                            currentFileBytes = bytes,
                            fileCount = fileCount,
                            wallDurationMs = wallMs,
                            // v1.16.3：累计挂起（漏录）时长与长挂起异常态，供主界面显示
                            suspendedDurationMs = suspended,
                            longMuteActive = micMuted && longMuteAlerted,
                            // 两个起始墙钟：总计=会话采集起点；本段=当前分段起点
                            // （与 currentFileWallDurationMs 同一基准，切段时同步重置）
                            totalStartWall = sessionStartWall,
                            segmentStartWall = pendingStartWall,
                            writtenDurationMs = writtenMs,
                            currentFileWallDurationMs = currentWallMs,
                            currentFileWrittenDurationMs = currentWrittenMs,
                            currentDb = levelDb,
                            message = when {
                                // v1.14.4/1.15：麦克风被后台掐断 / 被别的 App 抢占时
                                // 明确告知，避免「显示录音中、时间却全是静音」的误导。
                                micMuted -> {
                                    val base = if (muteReason == StopEventStore.Reason.MIC_PREEMPTED)
                                        "麦克风被其它应用占用" else "麦克风在后台被暂停"
                                    // v1.16.3：长时挂起直接显示已漏录时长，一眼看到缺口
                                    if (longMuteAlerted)
                                        "$base · 已挂起 ${FormatUtil.duration(suspended)} 未录，等待恢复"
                                    else "$base · 正在自动恢复（此段不计时）"
                                }
                                vadUnavailable -> "VAD 模型不可用 · 已降级为全量录制"
                                vad == null -> "录音中 · VAD 已关闭（全量录制）"
                                speakingNow -> "录音中 · 检测到人声对话$probText"
                                rawVoice -> "录音中 · 人声确认中$probText"
                                else -> "录音中 · 静音/噪声已丢弃$probText"
                            },
                            smartSceneEnabled = smartSceneOn,
                            smartFreqEnabled = smartFreqOn,
                            smartSceneName = if (smartSceneOn && sceneAdvisor != null)
                                sceneAdvisor.currentSceneName else "",
                            smartFreqLevel = if (smartFreqOn && adaptiveDecimation != null)
                                adaptiveDecimation.currentLevel else runtimeDecimation,
                            smartFreqObserving = smartFreqOn &&
                                adaptiveDecimation?.observing == true,
                            smartSilentSec = if (smartFreqOn && adaptiveDecimation != null)
                                adaptiveDecimation.silentSeconds else 0,
                            charging = isCharging
                        )
                    }
                }

                // ---- 跨进程活性心跳 ----
                // 只要循环还活着就持续刷新；进程一旦被强杀，心跳停止，
                // 超过 Prefs.STALE_AFTER_MS 后磁贴 / 启动自愈即判定「已不在录音」。
                // 与 150ms 的 UI 刷新解耦，避免高频写 SharedPreferences。
                if (now - lastHeartbeatUpdate >= Prefs.HEARTBEAT_INTERVAL_MS) {
                    lastHeartbeatUpdate = now
                    Prefs.beat(this@RecordingService)
                    // v1.15.1：采集通路正常时用当前墙钟刷新「最后保存到的时间」，
                    // 让被强杀 / 覆盖安装这类来不及封口的中断也能给出准确时刻；
                    // 挂起期（麦克风被掐断）数据并未写入，故不刷新，避免虚报。
                    if (!micMuted) Prefs.setLastSavedWall(this@RecordingService, wallNow)
                    // v1.16.3：长时挂起期间刷新「已丢失时长」，供磁贴/通知/主界面实时显示
                    if (micMuted && longMuteAlerted) {
                        Prefs.updateLongMuteLost(
                            this@RecordingService, (now - muteStartedAt).coerceAtLeast(0L)
                        )
                    }
                }

                // ---- 通知独立节流：前台服务通知必须常驻，但不必每秒重建 Notification ----
                if (now - lastNotifyUpdate >= NOTIFY_INTERVAL_MS) {
                    lastNotifyUpdate = now
                    val notifyName =
                        if (displayName == "—" && lastCompletedName.isNotEmpty())
                            lastCompletedName else displayName
                    val notifyWrittenMs = totalWrittenSamples * 1000L / sampleRate
                    notifyStatus(notifyName, notifyWrittenMs, fileCount)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "录音循环异常", e)
            fail("录音异常：${e.message}")
        } finally {
            // v1.14.4：closeCurrent 涉及文件封口/remux/复制，任何异常都不能挡住
            // 后面的 finish()（清状态 / 通知 / 磁贴 / WakeLock / stopSelf），
            // 否则会残留「僵尸录音中」。已写分片仍由 PartRecovery 下次恢复。
            runCatching { closeCurrent(System.currentTimeMillis()) }
                .onFailure { Log.e(TAG, "收尾 closeCurrent 失败，数据由分片恢复兜底", it) }
            runCatching { vad?.close() }
            runCatching {
                recorder?.stop()
                recorder?.release()
            }
            finish()
        }
    }

    // ---------------------------------------------------------------------
    // 前台服务 / 通知 / WakeLock
    // ---------------------------------------------------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "后台录音", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "7×24 小时持续录音状态"
                setSound(null, null)
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startForegroundSafely() {
        updateForegroundNotification(marked("准备录音"))
    }

    /**
     * **必须用 startForeground 更新通知，绝不能改用 NotificationManager.notify()。**
     *
     * notify() 会用一条普通通知覆盖掉前台服务通知，新通知不带
     * FLAG_FOREGROUND_SERVICE，于是：
     *  1. 进程被强杀后系统只会自动移除「前台服务通知」，这条常驻通知就成了
     *     永远删不掉的僵尸「录音中」通知（用户看到的正是这个）；
     *  2. ServiceCompat.stopForeground(STOP_FOREGROUND_REMOVE) 也不再可靠；
     *  3. 服务与前台状态解绑、优先级降级，反而更容易被系统回收。
     * 重复调用 startForeground(同一 ID) 是官方支持的「更新通知」方式。
     */
    @SuppressLint("MissingPermission")
    private fun updateForegroundNotification(text: CharSequence) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else 0
        runCatching {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(text), type
            )
        }.onFailure {
            Log.w(TAG, "刷新前台服务通知失败：${it.message}")
        }
    }

    private fun buildNotification(text: CharSequence): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            // 与快捷设置磁贴共用同一枚录音图标：状态栏小图标本身就表达
            // 「正在录音」，所以文案里不再重复写「录制中 / 正在录音」。
            .setSmallIcon(R.drawable.ic_qs_tile_record)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openPi)
            // 常驻通知上的一键停止：用自有停止图标，标签保持明确
            .addAction(R.drawable.ic_stop, "停止录音", stopPi)

        // 下次定时任务提示：折叠态用 subText（部分 ROM 会显示在时间旁），
        // 展开态用 BigTextStyle 追加一行，保证「下次 08:00 自动开始」可见，
        // 同时不把主行撑长到被截断，维持 v1.8 的压缩信息要求。
        val hint = ScheduleStore.nextHint(this)
        if (hint.isNotEmpty()) {
            builder.setSubText(hint)
            builder.setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(SpannableStringBuilder(text).append('\n').append(hint))
            )
        }
        return builder.build()
    }

    /** 最近一次通知文案，用于去重：内容未变就不必再走 Binder 刷新通知栏 */
    @Volatile
    private var lastNotifiedText = ""

    /**
     * 通知文案压缩：
     *  - 用一个红色录音点（●）表达「正在录音」状态，不再写「录制中 / 正在录音」；
     *  - 文件名去掉扩展名与「-录制中」临时标记，只保留可辨识的日期时间；
     *  - 段号与已录时长保留，整条通知一行读完。
     * ForegroundColorSpan 实现 ParcelableSpan，可安全跨进程传给 SystemUI 渲染。
     */
    private fun marked(body: String): CharSequence {
        val sp = SpannableString("● $body")
        sp.setSpan(
            ForegroundColorSpan(0xFFD64541.toInt()), 0, 1,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return sp
    }

    private fun compactName(name: String): String {
        if (name == "—") return name
        // substringBeforeLast 在无 '.' 时返回原串；再去掉临时文件名的状态后缀
        return name.substringBeforeLast('.', name).removeSuffix("-录制中")
    }

    private fun statusText(segment: Int, name: String, writtenMs: Long): CharSequence {
        // v1.16.3：麦克风长时间不可用时，通知栏首先亮出异常，避免「磁贴/通知恒显在录」
        // 的误导；正常时维持原来的「第 N 段 · 文件名 · 已录时长」。
        val mute = Prefs.longMute(this)
        if (mute != null) {
            return marked("⚠ 麦克风异常 · 已挂起 ${FormatUtil.duration(mute.lostMs)} 未录")
        }
        return marked(
            "第 $segment 段 · ${compactName(name)} · 已录 ${FormatUtil.duration(writtenMs)}"
        )
    }

    private fun notifyStatus(fileName: String, writtenMs: Long, fileCount: Int) {
        val text = statusText(fileCount, fileName, writtenMs)
        // 去重键带上「下次定时」提示：任务执行后 nextHint 变化，通知能及时刷新，
        // 不必再等下一段文件名/时长变化。长挂起时 text 本身已含丢失时长（每心跳刷新），
        // 会自然触发刷新，无需额外键。
        val plain = text.toString() + "|" + ScheduleStore.nextHint(this)
        if (plain == lastNotifiedText) return
        lastNotifiedText = plain
        // 走 startForeground 更新，保持通知与前台服务的关联（见 updateForegroundNotification）
        updateForegroundNotification(text)
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (!config.keepAwake) return
        releaseWakeLock()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "VadRecorder::Recording"
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }
}
