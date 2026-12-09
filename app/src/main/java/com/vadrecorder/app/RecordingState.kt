package com.vadrecorder.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 服务 -> 界面的单向状态总线（同进程，用 StateFlow 即可，无需广播/Binder）。 */
object RecordingState {

    data class Snapshot(
        val recording: Boolean = false,
        /** 当前帧是否被判定为语音（用于界面上的活动指示） */
        val speaking: Boolean = false,
        val currentFileName: String = "—",
        /** 最近一个已收尾（重命名完成）的输出文件名，便于界面回显起止时间 */
        val lastFileName: String = "",
        val currentFileBytes: Long = 0L,
        val fileCount: Int = 0,
        /** 从启动起的墙钟时长 */
        val wallDurationMs: Long = 0L,
        /**
         * 总计时段的起始墙钟（毫秒时间戳）：本次录音会话真正开始采集的时刻，
         * 界面显示「从 yyyyMMdd_HHmm 开始录制」。未录音时为 0。
         */
        val totalStartWall: Long = 0L,
        /**
         * 本段的起始墙钟（毫秒时间戳）：与 [currentFileWallDurationMs] 同一基准，
         * 每次切段后重置为切段时刻，界面显示「从 yyyyMMdd_HHmm 开始录制」。未录音时为 0。
         */
        val segmentStartWall: Long = 0L,
        /** 实际写入文件的音频时长（静音被 VAD 丢弃后会小于墙钟时长） */
        val writtenDurationMs: Long = 0L,
        /**
         * v1.16.3：本次会话累计的「麦克风挂起/不可用」时长（毫秒）。墙钟时长扣除它
         * 才是真实录制时长；界面据此显示「已挂起 XhXm 未录」，让用户一眼看到漏录缺口。
         */
        val suspendedDurationMs: Long = 0L,
        /** v1.16.3：当前是否处于长时间挂起（超过阈值），用于界面高亮异常态 */
        val longMuteActive: Boolean = false,
        /** 当前分片从创建到现在的墙钟时长：已分割保存的前面几段不计入 */
        val currentFileWallDurationMs: Long = 0L,
        /** 当前分片内实际写入的音频时长：已分割保存的前面几段不计入 */
        val currentFileWrittenDurationMs: Long = 0L,
        /** 当前输入电平 dBFS（相对满量程），范围 -60..0，未录音时为 -60 */
        val currentDb: Float = -60f,
        val outputRoot: String = "",
        val format: String = "",
        val message: String = "未开始录音",
        /** IMA 自动上传状态 */
        val uploadEnabled: Boolean = false,
        val uploadReady: Boolean = false,
        val uploadPending: Int = 0,
        val uploadDone: Int = 0,
        val uploadSkipped: Int = 0,
        val uploadMessage: String = "",
        val lastUploadError: String = "",
        /** 本次进程启动后，从崩溃残留里恢复出的录音文件数量 */
        val recoveredFiles: Int = 0,
        /** 智能场景：当前自动判定的场景名；空 = 尚未判定 */
        val smartSceneName: String = "",
        /** 智能频率：当前推理降频档 1/2/3 */
        val smartFreqLevel: Int = 1,
        /** 智能频率：当前是否处于「疑似信号触发的临时全频观察窗」（并非真有人声） */
        val smartFreqObserving: Boolean = false,
        /** 智能频率诊断：连续无确凿人声的累计秒数（底噪下应稳定增长） */
        val smartSilentSec: Int = 0,
        /** 设备是否正在充电：充电时智能档不降频，界面据此提示「充电中·全速」 */
        val charging: Boolean = false,
        /** 智能场景是否正在生效 */
        val smartSceneEnabled: Boolean = false,
        /** 智能频率是否正在生效 */
        val smartFreqEnabled: Boolean = false
    )

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    /**
     * 当前是否有界面在订阅状态。息屏 / 退后台后 MainActivity 的 collect 会被
     * repeatOnLifecycle 取消，此时服务侧据此把状态刷新降频，避免 7×24 空转。
     */
    val hasObservers: Boolean get() = _state.subscriptionCount.value > 0

    fun update(block: Snapshot.() -> Snapshot) = _state.update { it.block() }

    fun replace(snapshot: Snapshot) {
        _state.value = snapshot
    }
}
