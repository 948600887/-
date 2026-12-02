package com.example.stockdiary.network

import com.example.stockdiary.common.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException

/**
 * 请求级重试策略（命名值对象）。
 *
 * 只描述「重试几次、退避多长」，**不包含**失败分类（见
 * [com.example.stockdiary.common.FailureClassifier]）与具体请求逻辑。
 * 分红链路的持久退避（[com.example.stockdiary.data.repository.DividendRepository] 的
 * backoff）是另一套语义，刻意不并入这里。
 */
internal data class RetryPolicy(
    val maxRetries: Int = 3,
    val initialDelayMs: Long = 1000,
    val maxDelayMs: Long = 5000
)

/**
 * 请求级重试的唯一执行器：指数退避 + 可注入的「是否值得重试」判定。
 *
 * 抽出它之前，退避循环与取消重抛只写在 [NetworkRetryHelper] 里；现在执行机制只有这一份，
 * 调用方通过 [RetryPolicy] 表达差异。取消异常必须原样上抛，绝不包装成 `Result.Error`。
 */
internal object RetryExecutor {

    suspend fun <T> execute(
        policy: RetryPolicy,
        shouldRetry: (Exception) -> Boolean,
        onRetry: (attempt: Int, exception: Exception) -> Unit,
        block: suspend () -> Result<T>
    ): Result<T> {
        var currentDelay = policy.initialDelayMs
        var lastException: Exception? = null

        for (attempt in 1..policy.maxRetries) {
            try {
                val result = block()
                if (result.isSuccess) return result

                lastException = (result.exceptionOrNull() as? Exception) ?: IOException("未知错误")
                if (attempt < policy.maxRetries && shouldRetry(lastException)) {
                    onRetry(attempt, lastException)
                    delay(currentDelay)
                    currentDelay = (currentDelay * 2).coerceAtMost(policy.maxDelayMs)
                } else {
                    return Result.failure(lastException)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastException = e
                if (attempt < policy.maxRetries && shouldRetry(e)) {
                    onRetry(attempt, e)
                    delay(currentDelay)
                    currentDelay = (currentDelay * 2).coerceAtMost(policy.maxDelayMs)
                } else {
                    return Result.failure(e)
                }
            }
        }

        return Result.failure(lastException ?: IOException("达到最大重试次数"))
    }
}
