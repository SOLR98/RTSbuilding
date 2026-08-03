package com.rtsbuilding.rtsbuilding.api.storage;

/**
 * 权威提取操作的结果。
 *
 * @param key       请求的栈 key
 * @param extracted 实际提取的数量（物品或 mb）
 * @param failed    未能提取的数量
 */
public record ExtractResult(
        StableStackKey key,
        long extracted,
        long failed
) {

    public static ExtractResult success(StableStackKey key, long extracted) {
        return new ExtractResult(key, extracted, 0L);
    }

    public static ExtractResult failure(StableStackKey key, long requested) {
        return new ExtractResult(key, 0L, requested);
    }

    public boolean hasFailure() {
        return failed > 0L;
    }
}
