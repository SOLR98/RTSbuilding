package com.rtsbuilding.rtsbuilding.util;

import java.util.Map;

/**
 * Shared count normalization for storage summaries, recent entries, and UI
 * payload totals. A count only becomes {@code Long.MAX_VALUE} when arithmetic
 * really saturates there; normal large storage networks should remain finite.
 */
public final class RtsCountUtil {
    private RtsCountUtil() {
    }

    public static void mergeCount(Map<String, Long> counts, String key, long amount) {
        if (counts == null || key == null || key.isBlank()) {
            return;
        }
        long sanitized = sanitizeCount(amount);
        if (sanitized <= 0L) {
            return;
        }
        counts.merge(key, sanitized, RtsCountUtil::saturatedAdd);
    }

    public static long saturatedAdd(long a, long b) {
        long left = sanitizeCount(a);
        long right = sanitizeCount(b);
        if (left == Long.MAX_VALUE || right == Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        if (Long.MAX_VALUE - left < right) {
            return Long.MAX_VALUE;
        }
        return left + right;
    }

    public static long sanitizeCount(long value) {
        return value <= 0L ? 0L : value;
    }

    /**
     * 检测式累加：返回是否溢出（true = 已饱和到 Long.MAX_VALUE）。
     *
     * <p>区别于静默饱和的 {@link #saturatedAdd} —— 溢出时调用方应标记该条目
     * "超限"并触发全量重同步，保持客户端差值维护与服务端一致。
     */
    public static boolean safeAdd(long[] out, long a, long b) {
        long left = sanitizeCount(a);
        long right = sanitizeCount(b);
        if (left == Long.MAX_VALUE || right == Long.MAX_VALUE
                || Long.MAX_VALUE - left < right) {
            out[0] = Long.MAX_VALUE;
            return true;
        }
        out[0] = left + right;
        return false;
    }
}
