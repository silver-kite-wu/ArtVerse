package com.artverse.security;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class SlidingWindowRateLimiter {

    private static final DefaultRedisScript<Long> TOUCH_AND_COUNT_SCRIPT = new DefaultRedisScript<>("""
            redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, ARGV[2])
            redis.call('ZADD', KEYS[1], ARGV[1], ARGV[3])
            redis.call('EXPIRE', KEYS[1], ARGV[4])
            return redis.call('ZCARD', KEYS[1])
            """, Long.class);

    private static final DefaultRedisScript<Long> COUNT_SCRIPT = new DefaultRedisScript<>("""
            redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, ARGV[1])
            return redis.call('ZCARD', KEYS[1])
            """, Long.class);

    private static final DefaultRedisScript<Long> REMAINING_SECONDS_SCRIPT = new DefaultRedisScript<>("""
            redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, ARGV[1])
            local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            if #oldest == 0 then return 0 end
            local remaining = math.ceil((tonumber(oldest[2]) + tonumber(ARGV[2]) - tonumber(ARGV[3])) / 1000)
            if remaining < 1 then return 1 end
            return remaining
            """, Long.class);

    private final StringRedisTemplate redisTemplate;

    public RateLimitResult incrementAndCheck(String key, int windowSeconds, int maxRequests) {
        long count = increment(key, windowSeconds);
        return new RateLimitResult(count, count <= maxRequests);
    }

    public long increment(String key, int windowSeconds) {
        long now = System.currentTimeMillis();
        long windowStart = now - windowSeconds * 1000L;
        String member = now + ":" + UUID.randomUUID();
        Long count = redisTemplate.execute(
                TOUCH_AND_COUNT_SCRIPT,
                List.of(key),
                String.valueOf(now),
                String.valueOf(windowStart),
                member,
                String.valueOf(windowSeconds + 5)
        );
        return count == null ? 0L : count;
    }

    public long count(String key, int windowSeconds) {
        long windowStart = System.currentTimeMillis() - windowSeconds * 1000L;
        Long count = redisTemplate.execute(
                COUNT_SCRIPT,
                List.of(key),
                String.valueOf(windowStart)
        );
        return count == null ? 0L : count;
    }

    /** 距最早一次窗口内请求滑出窗口（即限流放宽）还需等待的秒数，无记录时返回 0 */
    public long remainingSeconds(String key, int windowSeconds) {
        long now = System.currentTimeMillis();
        Long remaining = redisTemplate.execute(
                REMAINING_SECONDS_SCRIPT,
                List.of(key),
                String.valueOf(now - windowSeconds * 1000L),
                String.valueOf(windowSeconds * 1000L),
                String.valueOf(now)
        );
        return remaining == null ? 0L : remaining;
    }

    public void clear(String key) {
        redisTemplate.delete(key);
    }

    public record RateLimitResult(long count, boolean allowed) {
    }
}
