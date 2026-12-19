package com.example.stockdiary.data.prefs

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 「哪些日期的快照是保底点」轻量持久层。
 *
 * ## 什么是保底点
 *
 * 收盘点（21:30 补偿 / 21:40 兜底）才是主路径；但兜底时刻过去后当天仍**一个点都没有**时，
 * 用当时库内可用数据强制落一个点，保证「每天不缺点」。这类点可能是在同步被截断、或场外
 * 基金仍是 T-1 的情况下落的，精度不如收盘点，长期图表上属可接受的小偏差。
 *
 * ## 为什么用 SharedPreferences 而不是加列
 *
 * 与 [SnapshotManualAdjustmentStore] 同一理由：`asset_snapshots` 加一列要把 DB 版本提到 19，
 * 而 v19 迁移没有真机可验证（`tools/check_invariants.py` 的 A7 锁 Room v18）。这个标记只影响
 * 「这一点是保底点还是收盘点」的展示与日志，丢了也不会算错金额。
 *
 * ## 清理时机（与写入路径严格对应）
 *
 * - 保底点写成功后 → [mark]；
 * - 该日被任何后续写入覆盖（收盘点覆盖 / 历史页重存 / 用户手动修正）→ [clear]
 *   （见 `SnapshotRepository.createSnapshot` / `updateSnapshotAmounts`）；
 * - 清空全部数据 → [clearAll]。
 *
 * 因此「日期在集合里」== 「该日当前这行是保底点」，不会出现收盘点被标成保底点。
 */
class SnapshotFloorPointStore private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _dates = MutableStateFlow(loadDates())
    val dates: StateFlow<Set<String>> = _dates.asStateFlow()

    @Synchronized
    fun mark(date: String) {
        update(_dates.value + date)
    }

    @Synchronized
    fun clear(date: String) {
        if (date !in _dates.value) return
        update(_dates.value - date)
    }

    @Synchronized
    fun clearAll() {
        update(emptySet())
    }

    private fun update(next: Set<String>) {
        if (next == _dates.value) return
        val snapshot = next.toSet()
        _dates.value = snapshot
        prefs.edit().putStringSet(KEY_DATES, snapshot).apply()
    }

    private fun loadDates(): Set<String> =
        prefs.getStringSet(KEY_DATES, emptySet())?.toSet() ?: emptySet()

    companion object {
        private const val PREFS_NAME = "snapshot_floor_point_prefs"
        private const val KEY_DATES = "floor_point_dates"

        @Volatile
        private var instance: SnapshotFloorPointStore? = null

        fun getInstance(context: Context): SnapshotFloorPointStore =
            instance ?: synchronized(this) {
                instance ?: SnapshotFloorPointStore(context.applicationContext)
                    .also { instance = it }
            }
    }
}
