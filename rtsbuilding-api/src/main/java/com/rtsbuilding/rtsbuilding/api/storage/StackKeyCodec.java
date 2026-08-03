package com.rtsbuilding.rtsbuilding.api.storage;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.item.ItemStack;

import java.nio.charset.StandardCharsets;

/**
 * 普通容器（"rts:vanilla"）条目的 StableStackKey 编解码工具。
 *
 * <p>客户端与服务端共用同一套序列化规则（count=1 的 ItemStack 的 NBT 文本形式），
 * 保证同一槽位内容在两端生成一致的 key —— 客户端据此做聚合/定位，
 * 操作时原样回传，服务端解码后执行权威 IO。
 */
public final class StackKeyCodec {

    private StackKeyCodec() {
    }

    /**
     * 将普通容器条目编码为稳定 key（数量归一到 1）。
     *
     * @param stack          容器槽位中的物品栈
     * @param registryAccess 注册表访问（组件序列化需要；客户端取
     *                       {@code Minecraft.getInstance().level.registryAccess()})
     */
    public static StableStackKey keyOf(ItemStack stack, RegistryAccess registryAccess) {
        ItemStack proto = stack.copy();
        proto.setCount(1);
        Tag tag = proto.saveOptional(registryAccess);
        if (tag == null) {
            // 兜底：仅物品 ID（真实栈不应发生）
            CompoundTag fallback = new CompoundTag();
            fallback.putString("i", BuiltInRegistries.ITEM.getKey(proto.getItem()).toString());
            tag = fallback;
        }
        return StableStackKey.of(StableStackKey.TYPE_RTS_VANILLA,
                tag.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 将 "rts:vanilla" key 解码回 count=1 的 ItemStack（服务端权威操作使用）。
     */
    public static ItemStack decodePrototype(StableStackKey key, RegistryAccess registryAccess) {
        if (!StableStackKey.TYPE_RTS_VANILLA.equals(key.typeId().toString())) return ItemStack.EMPTY;
        try {
            Tag parsed = TagParser.parseTag(new String(key.serializedKey(), StandardCharsets.UTF_8));
            if (!(parsed instanceof CompoundTag tag)) return ItemStack.EMPTY;
            ItemStack stack = ItemStack.parseOptional(registryAccess, tag);
            if (stack == null) return ItemStack.EMPTY;
            stack.setCount(1);
            return stack;
        } catch (Exception e) {
            return ItemStack.EMPTY;
        }
    }

    /** 从物品栈提取规范 itemId（注册名字符串）。 */
    public static String itemIdOf(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "";
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    // ======================================================================
    //  流体 key（"rts:fluid" / "bd:fluid" —— fluidId UTF-8 明文）
    // ======================================================================

    /**
     * 将流体注册 ID 编码为稳定 key（{@code typeId="rts:fluid"} + fluidId UTF-8）。
     * 服务端 tank 缓存与内部缓冲使用；客户端按 fluidId 聚合显示。
     */
    public static StableStackKey fluidKey(String fluidId) {
        return StableStackKey.of(StableStackKey.TYPE_RTS_FLUID,
                fluidId.getBytes(StandardCharsets.UTF_8));
    }

    /** 从流体稳定 key 解码 fluidId（支持 "rts:fluid" / "bd:fluid"；其他返回 null）。 */
    public static String fluidIdOf(StableStackKey key) {
        if (key == null || !isFluidKey(key)) return null;
        return new String(key.serializedKey(), StandardCharsets.UTF_8);
    }

    /** 该 key 是否流体身份（typeId path 含 "fluid"，覆盖 rts:fluid / bd:fluid 及未来扩展）。 */
    public static boolean isFluidKey(StableStackKey key) {
        return key != null && key.typeId() != null
                && key.typeId().getPath().contains("fluid");
    }
}
