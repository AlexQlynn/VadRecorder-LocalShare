package com.vadrecorder.app.ima

import android.app.AlertDialog
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 设置页用的知识库 / 文件夹选择器，网络请求一律在 IO 线程。 */
object ImaPicker {

    fun pickKnowledgeBase(
        activity: AppCompatActivity,
        cfg: ImaConfig,
        onPicked: (ImaApi.Named) -> Unit
    ) {
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { ImaApi.listKnowledgeBases(cfg) }
            }
            val list = result.getOrElse {
                toast(activity, "拉取知识库失败：${it.message}")
                return@launch
            }
            if (list.isEmpty()) {
                toast(activity, "该账号暂无可写入的知识库")
                return@launch
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            AlertDialog.Builder(activity)
                .setTitle("选择目标知识库")
                .setItems(list.map { it.name }.toTypedArray()) { _, which ->
                    onPicked(list[which])
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /** 文件夹支持逐级下钻；每一步都可以把「当前层级」选为上传目标 */
    fun pickFolder(
        activity: AppCompatActivity,
        cfg: ImaConfig,
        onPicked: (id: String, name: String) -> Unit
    ) {
        showLevel(activity, cfg, ArrayList(), onPicked)
    }

    private fun showLevel(
        activity: AppCompatActivity,
        cfg: ImaConfig,
        path: MutableList<ImaApi.Named>,
        onPicked: (id: String, name: String) -> Unit
    ) {
        activity.lifecycleScope.launch {
            val parentId = path.lastOrNull()?.id ?: ""
            val result = withContext(Dispatchers.IO) {
                runCatching { ImaApi.listFolders(cfg, parentId) }
            }
            val folders = result.getOrElse {
                toast(activity, "拉取文件夹失败：${it.message}")
                return@launch
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch

            val currentName = if (path.isEmpty()) "根目录" else path.joinToString(" / ") { it.name }
            val entries = ArrayList<String>()
            val actions = ArrayList<() -> Unit>()

            entries.add("选为上传目标：$currentName")
            actions.add { onPicked(parentId, currentName) }
            if (path.isNotEmpty()) {
                entries.add("返回上一级")
                actions.add {
                    path.removeAt(path.lastIndex)
                    showLevel(activity, cfg, path, onPicked)
                }
            }
            for (f in folders) {
                entries.add("进入文件夹：${f.name}")
                actions.add {
                    path.add(f)
                    showLevel(activity, cfg, path, onPicked)
                }
            }
            if (folders.isEmpty()) {
                val hint = if (path.isEmpty())
                    "（未列出子文件夹 · 可点第一项上传到此层级，或返回设置页手填文件夹 ID）"
                else
                    "（此文件夹下未列出子文件夹）"
                entries.add(hint)
                actions.add { toast(activity, hint) }
            }

            AlertDialog.Builder(activity)
                .setTitle("选择目标文件夹 · $currentName")
                .setItems(entries.toTypedArray()) { _, which ->
                    if (which < actions.size) actions[which]()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun toast(activity: AppCompatActivity, text: String) {
        if (!activity.isFinishing && !activity.isDestroyed) {
            Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
        }
    }
}
