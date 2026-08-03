package com.rtsbuilding.rtsbuilding.api.storage;

import net.minecraft.resources.ResourceLocation;

import java.util.Arrays;

/**
 * 键值存储（BD / AE2 / RS 网络）中栈的不透明稳定身份。
 *
 * <p>{@code typeId} 区分拥有该 key 的 addon（"bd:item"、"ae2:key"、
 * "rts:vanilla"、"rts:fluid" 等）；{@code serializedKey} 字节由 addon 注册的
 * codec 生成，客户端从不解码 —— 只存储、比较并原样回传以执行权威操作。
 *
 * <p>相等性基于完整序列化身份（含组件/NBT），因此同一物品的每个 NBT 变体
 * 都是不同的 key。
 *
 * <p><b>注意：</b>record 自动生成的 equals/hashCode 对数组做引用比较 ——
 * 本 record 覆写为 {@link Arrays#equals(byte[], byte[])} /
 * {@link Arrays#hashCode(byte[])}。
 */
public record StableStackKey(
        ResourceLocation typeId,
        byte[] serializedKey
) {

    // ======================================================================
    //  已知 typeId
    // ======================================================================

    /** 普通 {@code IItemHandler} 容器（槽位协议）。 */
    public static final String TYPE_RTS_VANILLA = "rts:vanilla";

    /** 超越维度物品网络。 */
    public static final String TYPE_BD_ITEM = "bd:item";

    /** 应用能源 2 网络 key。 */
    public static final String TYPE_AE2_KEY = "ae2:key";

    /** 精致存储网络 key。 */
    public static final String TYPE_RS_KEY = "rs:key";

    /** 普通流体 tank（无槽位，fluidId 身份）。 */
    public static final String TYPE_RTS_FLUID = "rts:fluid";

    /** 超越维度流体网络。 */
    public static final String TYPE_BD_FLUID = "bd:fluid";

    // ======================================================================
    //  工厂方法
    // ======================================================================

    public static StableStackKey of(String typeId, byte[] serializedKey) {
        return new StableStackKey(ResourceLocation.parse(typeId), serializedKey);
    }

    // ======================================================================
    //  record 覆写（byte[] 值语义）
    // ======================================================================

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof StableStackKey that)) return false;
        return typeId.equals(that.typeId) && Arrays.equals(serializedKey, that.serializedKey);
    }

    @Override
    public int hashCode() {
        return 31 * typeId.hashCode() + Arrays.hashCode(serializedKey);
    }

    @Override
    public String toString() {
        return "StableStackKey[" + typeId + ", " + serializedKey.length + "B]";
    }
}
