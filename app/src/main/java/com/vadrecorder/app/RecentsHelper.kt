package com.vadrecorder.app

import android.app.ActivityManager
import android.content.Context
import android.util.Log

/**
 * 「永久隐藏多任务卡片」的实现（v1.16）。
 *
 * 旧版 v1.15.2 用 finishAndRemoveTask() 一次性把当前 task 从最近任务移除，
 * 但重新打开 App 会新建 task，卡片随之恢复——用户明确说这不是想要的「永久隐藏」。
 *
 * 现改用官方 API [ActivityManager.AppTask.setExcludeFromRecents]（API 21+，minSdk 26 满足）：
 * 把本应用所有 task 标记为「不进入最近任务列表」。开关状态持久化在 [Prefs]，
 * 并在每次 MainActivity 创建 / 回前台时由 [apply] 重新应用，因此：
 *  - 开启后，即便重新打开 App 新建了 task，也会立刻被排除 → 永久隐藏；
 *  - 关闭后，当前 task 立刻重新加入最近任务 → 恢复显示。
 *
 * 全程不改桌面图标（不像 activity-alias 方案那样换 launcher 组件）、不触发
 * onTaskRemoved、不影响前台录音服务，只是系统「最近任务」列表不展示卡片。
 * 用户仍可用桌面图标 / 磁贴 / 通知 / 定时 / 快捷方式正常打开本应用。
 */
object RecentsHelper {
    private const val TAG = "RecentsHelper"

    /**
     * 按 [Prefs.hideFromRecents] 的当前值，把本应用所有 task 设为
     * 「排除 / 不排除最近任务」。应在 MainActivity.onCreate 与 onResume 调用，
     * 保证新建 task 也被覆盖。
     */
    fun apply(context: Context) {
        apply(context, Prefs.hideFromRecents(context))
    }

    /** 立即按给定值应用（供开关切换时调用，无需等下一次 onResume） */
    fun apply(context: Context, enabled: Boolean) {
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return
            // getAppTasks() 只返回调用方（本应用）自己的 task，安全可见。
            val tasks = am.appTasks
            if (tasks.isNullOrEmpty()) {
                Log.d(TAG, "no app tasks yet, requested=$enabled")
                return
            }
            for (task in tasks) {
                runCatching { task.setExcludeFromRecents(enabled) }
                    .onFailure { Log.w(TAG, "setExcludeFromRecents($enabled) failed", it) }
            }
            Log.d(TAG, "applied excludeFromRecents=$enabled to ${tasks.size} task(s)")
        }.onFailure {
            Log.w(TAG, "apply($enabled) failed", it)
        }
    }
}
