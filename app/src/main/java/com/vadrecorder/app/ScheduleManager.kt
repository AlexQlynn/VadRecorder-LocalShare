package com.vadrecorder.app

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 定时任务的精确闹钟调度。
 *
 * **只挂「下一次最近任务」一个闹钟，执行后链式重挂下一个**（而非给每条任务各挂一个），
 * 避免大量闹钟常驻；开机 / 任务增删改 / App 启动 / 服务启停都会兜底重算，防止链断。
 *
 * **为什么闹钟落点直接是 [RecordingService]，而不是 BroadcastReceiver**
 *
 * Android 12(API 31)+ 禁止后台启动前台服务，官方豁免之一是「应用调用精确闹钟完成
 * 用户请求的操作」；但 Android 14(API 34，本项目 targetSdk) 对 microphone 这类
 * **「使用中」权限**还有第二层限制：即便命中后台启动豁免，系统在创建服务时仍会
 * 检查 App 是否处于前台，否则抛 SecurityException。而「使用中」权限限制的豁免
 * 清单里包含 **「系统组件启动服务」**。
 *
 * 因此这里用 [PendingIntent.getForegroundService] 把闹钟交给 [AlarmManager]：
 * 触发时由**系统组件**代为发送 PendingIntent 拉起服务，两层限制都合法命中。
 * 若改成 Receiver 里自己 `startForegroundService()`，则不属于「系统组件启动」，
 * 在 Android 14 上会被拒绝 —— 定时「开始」就会静默失效。
 *
 * 权限：`SCHEDULE_EXACT_ALARM`（API 31/32）与 `USE_EXACT_ALARM`（API 33+，自动授予）。
 * 若用户仍可在系统里关掉「闹钟和提醒」，[canScheduleExactAlarms] 检测后降级为
 * `setAndAllowWhileIdle`（Doze 下可能延迟几分钟，符合「错过的任务不补、延迟仍执行」）。
 */
object ScheduleManager {

    /** 闹钟触发时发给 RecordingService 的 action */
    const val ACTION_SCHEDULED = "com.vadrecorder.app.action.SCHEDULED"
    /** 该时刻到点的任务 id 数组（同一时刻可能有多条） */
    const val EXTRA_IDS = "schedule_ids"

    private const val REQ_ALARM = 4201
    private const val REQ_SHOW = 4202

    enum class Decision { START, SPLIT, STOP, NOOP }

    fun canScheduleExactAlarms(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
            }.getOrDefault(false)
        } else true

    /** 引导用户到「闹钟和提醒」特殊权限页（仅在检测为未授权时调用） */
    fun requestExactAlarmPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            activity.startActivity(
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData(Uri.parse("package:${activity.packageName}"))
            )
        }
    }

    /**
     * 构造闹钟 PendingIntent。extras 不参与 PendingIntent 身份匹配，
     * 所以 cancel 时用同一个 (action, class, requestCode) 即可精确取消旧的。
     */
    private fun alarmIntent(c: Context, ids: Array<String>?): PendingIntent {
        val i = Intent(c, RecordingService::class.java).apply {
            action = ACTION_SCHEDULED
            if (ids != null) putExtra(EXTRA_IDS, ids)
        }
        return PendingIntent.getForegroundService(
            c, REQ_ALARM, i,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun showIntent(c: Context): PendingIntent = PendingIntent.getActivity(
        c, REQ_SHOW,
        Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** 取消当前闹钟并按最新任务表重挂「下一次」。可在任意线程安全调用。 */
    fun reschedule(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        // 先取消旧闹钟（身份匹配，与 extras 无关）
        runCatching { am.cancel(alarmIntent(c, null)) }
        val next = ScheduleStore.nextTrigger(c) ?: return
        val ids = next.second.map { it.id }.toTypedArray()
        val op = alarmIntent(c, ids)
        if (!canScheduleExactAlarms(c)) {
            // 用户关闭了「闹钟和提醒」：降级为不精确闹钟，Doze 下延迟几分钟仍会执行
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.first, op)
            }
            return
        }
        runCatching {
            am.setAlarmClock(AlarmManager.AlarmClockInfo(next.first, showIntent(c)), op)
        }.onFailure {
            // 个别 ROM 对 setAlarmClock 有额外约束，退回精确闹钟 API
            runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.first, op)
            }
        }
    }

    /**
     * 闹钟到点时的决策：
     *  - 同一秒多条任务按优先级 **STOP > SPLIT > START** 消解（停止最安全、切段次之）；
     *  - 幂等状态用 [Prefs.isAlive] 落盘心跳（跨进程可信），不用内存 StateFlow；
     *  - **当前已经是目标状态 → NOOP，完全静默**：START 时已在录、STOP/SPLIT 时未录，
     *    都不启停、不写日志、不弹提示；
     *  - 「仅一次」任务执行后置为停用；最后链式重挂下一个闹钟。
     */
    fun onAlarmFired(c: Context, ids: Array<String>?): Decision {
        val idSet = ids?.toSet() ?: emptySet()
        val rules = ScheduleStore.load(c).filter { it.id in idSet && it.enabled }
        val decision = if (rules.isEmpty()) {
            Decision.NOOP
        } else {
            // 同刻多任务取优先级最高的那个动作
            val action = rules.maxByOrNull { ScheduleAction.priority(it.action) }!!.action
            val alive = Prefs.isAlive(c)
            when (action) {
                ScheduleAction.START -> if (!alive) Decision.START else Decision.NOOP
                ScheduleAction.SPLIT -> if (alive) Decision.SPLIT else Decision.NOOP
                ScheduleAction.STOP -> if (alive) Decision.STOP else Decision.NOOP
            }
        }
        ScheduleStore.markOnceDone(c, idSet)
        reschedule(c)
        return decision
    }
}
