package com.rtsbuilding.rtsbuilding.api.storage;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import javax.annotation.Nullable;
import java.util.UUID;

/**
 * 同步协议中存储容器的稳定身份。
 *
 * <p>由 {@code (sourceType, kind, dimension, pos[, backpackUuid])} 组成：不同维度
 * 中相同坐标的方块彼此独立；虚拟容器（网络、缓冲）拥有自己的身份空间。
 * {@code kind} 区分同一方块上的物品容器与流体容器（不同协议/身份模型），
 * 保证二者不会共享 key。
 *
 * <p>本 record 只承载身份 —— 显示名、权限与能力解析由外部服务负责。
 */
public record ContainerKey(
        byte sourceType,
        byte kind,
        ResourceKey<Level> dimension,
        BlockPos pos,
        @Nullable UUID backpackUuid
) {

    // ======================================================================
    //  内容类型
    // ======================================================================

    /** 物品容器（槽位协议或键值物品网络）。 */
    public static final byte KIND_ITEM = 0;

    /** 流体容器（tank / 流体网络 / 内部流体缓冲）。 */
    public static final byte KIND_FLUID = 1;

    // ======================================================================
    //  来源类型
    // ======================================================================

    /** 普通方块容器（箱子、熔炉、抽屉等）。 */
    public static final byte SOURCE_VANILLA = 0;

    /** 应用能源 2 网络存储。 */
    public static final byte SOURCE_AE2 = 1;

    /** 超越维度网络。 */
    public static final byte SOURCE_BEYOND_DIMENSIONS = 2;

    /** 精致存储网络。 */
    public static final byte SOURCE_REFINED_STORAGE = 3;

    /** 精妙背包（或其他背包 provider）。 */
    public static final byte SOURCE_BACKPACK = 4;

    /** 漏斗缓冲（虚拟容器）。 */
    public static final byte SOURCE_FUNNEL = 5;

    /** 内部流体缓冲（虚拟容器）。 */
    public static final byte SOURCE_INTERNAL_FLUID = 6;

    /** 快捷槽位 UI 记忆（虚拟容器）。 */
    public static final byte SOURCE_QUICK_SLOTS = 7;

    /** GUI 绑定 UI 记忆（虚拟容器）。 */
    public static final byte SOURCE_GUI_BINDINGS = 8;

    /** 其他内部/虚拟容器保留位。 */
    public static final byte SOURCE_INTERNAL = 9;

    // ======================================================================
    //  工厂方法
    // ======================================================================

    public static ContainerKey vanilla(ResourceKey<Level> dimension, BlockPos pos) {
        return new ContainerKey(SOURCE_VANILLA, KIND_ITEM, dimension, pos, null);
    }

    public static ContainerKey vanillaFluid(ResourceKey<Level> dimension, BlockPos pos) {
        return new ContainerKey(SOURCE_VANILLA, KIND_FLUID, dimension, pos, null);
    }

    public static ContainerKey network(byte sourceType, ResourceKey<Level> dimension, BlockPos virtualPos) {
        return new ContainerKey(sourceType, KIND_ITEM, dimension, virtualPos, null);
    }

    public static ContainerKey networkFluid(byte sourceType, ResourceKey<Level> dimension, BlockPos virtualPos) {
        return new ContainerKey(sourceType, KIND_FLUID, dimension, virtualPos, null);
    }

    public static ContainerKey backpack(ResourceKey<Level> dimension, BlockPos pos, UUID backpackUuid) {
        return new ContainerKey(SOURCE_BACKPACK, KIND_ITEM, dimension, pos, backpackUuid);
    }

    public static ContainerKey virtual(byte sourceType, ResourceKey<Level> dimension) {
        return new ContainerKey(sourceType, KIND_ITEM, dimension, BlockPos.ZERO, null);
    }

    public static ContainerKey virtualFluid(byte sourceType, ResourceKey<Level> dimension) {
        return new ContainerKey(sourceType, KIND_FLUID, dimension, BlockPos.ZERO, null);
    }

    /** 该 key 是否标识流体容器。 */
    public boolean isFluid() {
        return kind == KIND_FLUID;
    }

    /** 该 key 是否标识虚拟（非方块）容器。 */
    public boolean isVirtual() {
        return sourceType != SOURCE_VANILLA && sourceType != SOURCE_BACKPACK;
    }
}
