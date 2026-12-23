package com.example.stockdiary.utils

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * 性能监控工具
 * 用于记录应用性能指标，如启动时间、网络请求时间、数据库操作时间等
 */
object PerformanceMonitor {
    private val performanceMetrics = ConcurrentHashMap<String, MutableList<Long>>()
    private val startTimeMap = ConcurrentHashMap<String, Long>()
    private val startTimestampMap = ConcurrentHashMap<String, Long>()

    /** 会话计时：并发请求各持一个 id，避免同名 tag 互相覆盖 / 提前删除 startTime。 */
    private val nextSessionId = java.util.concurrent.atomic.AtomicLong(0)
    private val sessionStartTimes = ConcurrentHashMap<Long, Long>()
    private val sessionTags = ConcurrentHashMap<Long, String>()

    /** 开启一次独立计时会话，返回 sessionId（供并发调用各自持有，不共享 tag）。 */
    fun startSession(tag: String): Long {
        val id = nextSessionId.incrementAndGet()
        sessionTags[id] = tag
        sessionStartTimes[id] = SystemClock.elapsedRealtime()
        return id
    }

    /** 结束会话计时并按 tag 记账；会话不存在返回 0。 */
    fun endSession(sessionId: Long): Long {
        val startTime = sessionStartTimes.remove(sessionId) ?: return 0
        val tag = sessionTags.remove(sessionId) ?: return 0
        val duration = SystemClock.elapsedRealtime() - startTime
        recordMetric(tag, duration)
        return duration
    }
    
    /**
     * 开始计时
     * @param tag 计时标签
     */
    fun start(tag: String) {
        startTimeMap[tag] = SystemClock.elapsedRealtime()
        startTimestampMap[tag] = System.currentTimeMillis()
    }
    
    /**
     * 结束计时并记录时间
     * @param tag 计时标签
     * @return 耗时（毫秒）
     */
    fun end(tag: String): Long {
        val startTime = startTimeMap.remove(tag)
        if (startTime == null) return 0
        
        val duration = SystemClock.elapsedRealtime() - startTime
        recordMetric(tag, duration)
        return duration
    }
    
    /**
     * 记录性能指标
     * @param tag 指标标签
     * @param value 指标值
     */
    fun recordMetric(tag: String, value: Long) {
        val metricList = performanceMetrics.getOrPut(tag) {
            java.util.Collections.synchronizedList(mutableListOf())
        }
        // 并发取价会同时写同一 tag：列表加锁后再 add / 裁剪，避免丢更新或越界。
        synchronized(metricList) {
            metricList.add(value)
            // 限制每个标签的记录数量
            if (metricList.size > 100) {
                metricList.removeAt(0)
            }
        }
    }
    
    /**
     * 获取性能指标统计
     * @param tag 指标标签
     * @return 统计结果
     */
    fun getMetricStats(tag: String): MetricStats? {
        // 拷贝一份快照再统计：其他线程同时在 recordMetric 写同一 tag
        val metrics = performanceMetrics[tag]?.let { list ->
            synchronized(list) { list.toList() }
        }
        if (metrics == null || metrics.isEmpty()) return null
        
        val min = metrics.minOrNull() ?: 0
        val max = metrics.maxOrNull() ?: 0
        val avg = metrics.average().toLong()
        val total = metrics.sum()
        val count = metrics.size
        
        return MetricStats(min, max, avg, total, count)
    }
    
    /**
     * 清除所有性能指标
     */
    fun clear() {
        performanceMetrics.clear()
        startTimeMap.clear()
        startTimestampMap.clear()
    }
    
    /**
     * 导出性能报告
     * @return 性能报告字符串
     */
    fun exportReport(): String {
        val sb = StringBuilder()
        sb.append("性能报告\n")
        sb.append("====================\n")
        
        performanceMetrics.forEach { (tag, _) ->
            val stats = getMetricStats(tag)
            if (stats != null) {
                sb.append("$tag:\n")
                sb.append("  最小值: ${stats.min}ms\n")
                sb.append("  最大值: ${stats.max}ms\n")
                sb.append("  平均值: ${stats.avg}ms\n")
                sb.append("  总耗时: ${stats.total}ms\n")
                sb.append("  次数: ${stats.count}\n")
                sb.append("\n")
            }
        }
        
        return sb.toString()
    }
    
    /**
     * 性能指标统计数据类
     */
    data class MetricStats(
        val min: Long,
        val max: Long,
        val avg: Long,
        val total: Long,
        val count: Int
    )
}
