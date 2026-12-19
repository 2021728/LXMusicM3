package app.lxmusic.data.script

import app.lxmusic.domain.DefaultSourceLimitConfig
import app.lxmusic.domain.SourceLimitConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.min
import kotlin.time.TimeSource

private fun defaultMonotonicClock(): () -> Long {
    val origin = TimeSource.Monotonic.markNow()
    return { origin.elapsedNow().inWholeMilliseconds }
}

/**
 * 按 sourceKey 命名的令牌桶，挂载在脚本 HTTP 桥接入口。
 * 配置变更即时生效：对应 key 的桶会被重建为满额 burst。
 */
class RateLimitService(
    private val nowMs: () -> Long = defaultMonotonicClock(),
) {
    private data class Bucket(var tokens: Double, var lastRefillMs: Long)

    private val mutex = Mutex()
    private val configs = mutableMapOf<String, SourceLimitConfig>()
    private val buckets = mutableMapOf<String, Bucket>()

    suspend fun setConfig(config: SourceLimitConfig) = mutex.withLock {
        configs[config.sourceKey] = config
        if (config.sourceKey == DefaultSourceLimitConfig.sourceKey) {
            buckets.clear()
        } else {
            buckets.remove(config.sourceKey)
        }
    }

    suspend fun updateConfigs(configs: List<SourceLimitConfig>) = mutex.withLock {
        configs.forEach { config ->
            this.configs[config.sourceKey] = config
            if (config.sourceKey == DefaultSourceLimitConfig.sourceKey) {
                buckets.clear()
            } else {
                buckets.remove(config.sourceKey)
            }
        }
    }

    suspend fun configFor(sourceKey: String): SourceLimitConfig = mutex.withLock {
        configs[sourceKey] ?: configs[DefaultSourceLimitConfig.sourceKey] ?: DefaultSourceLimitConfig
    }

    suspend fun tryAcquire(sourceKey: String): Boolean = mutex.withLock {
        val config = configs[sourceKey] ?: configs[DefaultSourceLimitConfig.sourceKey] ?: DefaultSourceLimitConfig
        val now = nowMs()
        val bucket = buckets.getOrPut(sourceKey) { Bucket(config.burst.toDouble(), now) }

        val elapsed = (now - bucket.lastRefillMs).coerceAtLeast(0)
        if (elapsed > 0) {
            val periodMs = config.period.inWholeMilliseconds.coerceAtLeast(1)
            val refillPerMs = config.maxCalls.toDouble() / periodMs.toDouble()
            bucket.tokens = min(config.burst.toDouble(), bucket.tokens + elapsed * refillPerMs)
            bucket.lastRefillMs = now
        }

        if (bucket.tokens >= 1.0) {
            bucket.tokens -= 1.0
            true
        } else {
            false
        }
    }
}
