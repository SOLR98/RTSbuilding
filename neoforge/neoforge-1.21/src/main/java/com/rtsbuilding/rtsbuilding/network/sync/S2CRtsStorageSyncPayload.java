package com.rtsbuilding.rtsbuilding.network.sync;

import com.rtsbuilding.rtsbuilding.RtsbuildingMod;
import com.rtsbuilding.rtsbuilding.api.storage.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 容器级存储同步包（新协议，取代页面往返）。
 *
 * <p>携带按容器的更新（槽位或条目协议）以及可选的非容器区段
 * （linkedInfo / settings / quickSlots / guiBindings / funnel）。
 * 大包按 {@code (sessionId, totalSegments, segmentIndex)} 分片；
 * 进度随分片元数据下发。
 *
 * <p><b>全量同步约定：</b>{@code baseRevision = -1} 的容器更新是权威的全量
 * 替换 —— 客户端无条件应用，并把消费指针设为 {@code newRevision}。
 */
public record S2CRtsStorageSyncPayload(
        int sessionId,
        int totalSegments,
        int segmentIndex,
        byte progressKind,
        int progressCurrent,
        int progressTotal,
        @Nullable String progressName,
        List<ContainerUpdate> containers,
        @Nullable LinkedInfoSection linkedInfo,
        @Nullable SettingsSection settings,
        @Nullable QuickSlotsUpdate quickSlots,
        @Nullable GuiBindingsUpdate guiBindings,
        @Nullable FunnelUpdate funnel
) implements CustomPacketPayload {

    public static final byte PROGRESS_NONE = 0;
    public static final byte PROGRESS_COUNTED = 1;
    public static final byte PROGRESS_NAMED = 2;

    /** 标记权威全量替换的哨兵 base revision。 */
    public static final int FULL_SYNC_BASE = -1;

    public static final Type<S2CRtsStorageSyncPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(RtsbuildingMod.MODID, "s2c_rts_storage_sync"));

    // ======================================================================
    //  非容器区段
    // ======================================================================

    /** 链接存储信息 —— 条目列表（null = 无变更，空列表 = 无链接）。 */
    public record LinkedInfoSection(List<LinkedEntry> entries) {
    }

    public record LinkedEntry(
            long posPacked,
            String dimension,
            String name,
            byte mode,
            int priority,
            String iconItemId,
            boolean worldAvailable,
            boolean invalid
    ) {
    }

    /** 设置 —— 每个字段可空（null = 无变更）。 */
    public record SettingsSection(
            @Nullable Boolean autoStoreMinedDrops,
            @Nullable Boolean useBdNetwork,
            @Nullable Boolean funnelEnabled
    ) {
    }

    /** 快捷槽位 —— 固定 27 格数组；{@code full=true} 整体替换，否则单格。 */
    public record QuickSlotsUpdate(boolean full, List<QuickSlotEntry> entries) {
    }

    public record QuickSlotEntry(byte slotIndex, @Nullable String itemId, @Nullable ItemStack preview) {
    }

    /** GUI 绑定 —— 固定 8 格数组；{@code full=true} 整体替换，否则单格。 */
    public record GuiBindingsUpdate(boolean full, List<GuiBindingEntry> entries) {
    }

    public record GuiBindingEntry(byte slotIndex, @Nullable GuiBindingData data) {
    }

    public record GuiBindingData(
            long posPacked,
            String dimension,
            String label,
            String itemId,
            byte face
    ) {
    }

    /** 漏斗 —— 目标位置；{@code present=false} 清除目标。 */
    public record FunnelUpdate(boolean present, long targetPosPacked) {
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    // ======================================================================
    //  流编解码
    // ======================================================================

    public static final StreamCodec<RegistryFriendlyByteBuf, S2CRtsStorageSyncPayload> STREAM_CODEC = StreamCodec.of(
            S2CRtsStorageSyncPayload::encode,
            S2CRtsStorageSyncPayload::decode);

    private static void encode(RegistryFriendlyByteBuf buf, S2CRtsStorageSyncPayload p) {
        buf.writeVarInt(p.sessionId());
        buf.writeVarInt(p.totalSegments());
        buf.writeVarInt(p.segmentIndex());
        buf.writeByte(p.progressKind());
        buf.writeVarInt(p.progressCurrent());
        buf.writeVarInt(p.progressTotal());
        buf.writeNullable(p.progressName(), (b, s) -> b.writeUtf(s, 256));

        buf.writeCollection(p.containers(), (bb, u) -> encodeContainerUpdate((RegistryFriendlyByteBuf) bb, u));

        buf.writeNullable(p.linkedInfo(), (b, s) -> {
            b.writeCollection(s.entries(), (bb, e) -> {
                bb.writeLong(e.posPacked());
                bb.writeUtf(e.dimension(), 128);
                bb.writeUtf(e.name() == null ? "" : e.name(), 128);
                bb.writeByte(e.mode());
                bb.writeVarInt(e.priority());
                bb.writeUtf(e.iconItemId() == null ? "" : e.iconItemId(), 128);
                bb.writeBoolean(e.worldAvailable());
                bb.writeBoolean(e.invalid());
            });
        });
        buf.writeNullable(p.settings(), (b, s) -> {
            b.writeNullable(s.autoStoreMinedDrops(), (bb, v) -> bb.writeBoolean(v));
            b.writeNullable(s.useBdNetwork(), (bb, v) -> bb.writeBoolean(v));
            b.writeNullable(s.funnelEnabled(), (bb, v) -> bb.writeBoolean(v));
        });
        buf.writeNullable(p.quickSlots(), (b, s) -> {
            b.writeBoolean(s.full());
            b.writeCollection(s.entries(), (bb, e) -> {
                bb.writeByte(e.slotIndex());
                bb.writeNullable(e.itemId(), (bbb, v) -> bbb.writeUtf(v, 128));
                writeStackNullable((RegistryFriendlyByteBuf) bb, e.preview());
            });
        });
        buf.writeNullable(p.guiBindings(), (b, s) -> {
            b.writeBoolean(s.full());
            b.writeCollection(s.entries(), (bb, e) -> {
                bb.writeByte(e.slotIndex());
                bb.writeNullable(e.data(), (bbb, d) -> {
                    bbb.writeLong(d.posPacked());
                    bbb.writeUtf(d.dimension(), 128);
                    bbb.writeUtf(d.label() == null ? "" : d.label(), 128);
                    bbb.writeUtf(d.itemId() == null ? "" : d.itemId(), 128);
                    bbb.writeByte(d.face());
                });
            });
        });
        buf.writeNullable(p.funnel(), (b, s) -> {
            b.writeBoolean(s.present());
            b.writeLong(s.targetPosPacked());
        });
    }

    private static S2CRtsStorageSyncPayload decode(RegistryFriendlyByteBuf buf) {
        int sessionId = buf.readVarInt();
        int totalSegments = buf.readVarInt();
        int segmentIndex = buf.readVarInt();
        byte progressKind = buf.readByte();
        int progressCurrent = buf.readVarInt();
        int progressTotal = buf.readVarInt();
        String progressName = buf.readNullable(b -> b.readUtf(256));

        List<ContainerUpdate> containers = buf.readCollection(ArrayList::new,
                bb -> decodeContainerUpdate((RegistryFriendlyByteBuf) bb));

        LinkedInfoSection linkedInfo = buf.readNullable(b -> {
            List<LinkedEntry> entries = b.readCollection(ArrayList::new, bb -> new LinkedEntry(
                    bb.readLong(),
                    bb.readUtf(128),
                    bb.readUtf(128),
                    bb.readByte(),
                    bb.readVarInt(),
                    bb.readUtf(128),
                    bb.readBoolean(),
                    bb.readBoolean()));
            return new LinkedInfoSection(entries);
        });
        SettingsSection settings = buf.readNullable(b -> new SettingsSection(
                b.readNullable(bb -> bb.readBoolean()),
                b.readNullable(bb -> bb.readBoolean()),
                b.readNullable(bb -> bb.readBoolean())));
        QuickSlotsUpdate quickSlots = buf.readNullable(b -> {
            boolean full = b.readBoolean();
            List<QuickSlotEntry> entries = b.readCollection(ArrayList::new, bb -> new QuickSlotEntry(
                    bb.readByte(),
                    bb.readNullable(bbb -> bbb.readUtf(128)),
                    readStackNullable((RegistryFriendlyByteBuf) bb)));
            return new QuickSlotsUpdate(full, entries);
        });
        GuiBindingsUpdate guiBindings = buf.readNullable(b -> {
            boolean full = b.readBoolean();
            List<GuiBindingEntry> entries = b.readCollection(ArrayList::new, bb -> new GuiBindingEntry(
                    bb.readByte(),
                    bb.readNullable(bbb -> new GuiBindingData(
                            bbb.readLong(),
                            bbb.readUtf(128),
                            bbb.readUtf(128),
                            bbb.readUtf(128),
                            bbb.readByte()))));
            return new GuiBindingsUpdate(full, entries);
        });
        FunnelUpdate funnel = buf.readNullable(b -> new FunnelUpdate(
                b.readBoolean(),
                b.readLong()));

        return new S2CRtsStorageSyncPayload(sessionId, totalSegments, segmentIndex,
                progressKind, progressCurrent, progressTotal, progressName,
                containers, linkedInfo, settings, quickSlots, guiBindings, funnel);
    }

    // ======================================================================
    //  容器更新编解码
    // ======================================================================

    public static void encodeContainerUpdate(RegistryFriendlyByteBuf buf, ContainerUpdate update) {
        if (update instanceof ContainerUpdate.SlotUpdate su) {
            buf.writeByte(0);
            encodeContainerKey(buf, su.key());
            buf.writeVarInt(su.baseRevision());
            buf.writeVarInt(su.newRevision());
            buf.writeCollection(su.changes(), (b, c) -> {
                b.writeVarInt(c.slotIndex());
                b.writeNullable(c.oldItemId(), (bb, v) -> bb.writeUtf(v, 128));
                b.writeNullable(c.newItemId(), (bb, v) -> bb.writeUtf(v, 128));
                b.writeVarLong(c.newCount());
                writeStackNullable((RegistryFriendlyByteBuf) b, c.newPrototype());
            });
        } else if (update instanceof ContainerUpdate.EntryUpdate eu) {
            buf.writeByte(1);
            encodeContainerKey(buf, eu.key());
            buf.writeVarInt(eu.baseRevision());
            buf.writeVarInt(eu.newRevision());
            buf.writeCollection(eu.changes(), (b, c) -> {
                encodeStableStackKey((RegistryFriendlyByteBuf) b, c.key());
                b.writeVarLong(c.newAmount());
                b.writeVarLong(c.newCapacity());
                writeStackNullable((RegistryFriendlyByteBuf) b, c.prototype());
            });
        }
    }

    public static ContainerUpdate decodeContainerUpdate(RegistryFriendlyByteBuf buf) {
        byte kind = buf.readByte();
        ContainerKey key = decodeContainerKey(buf);
        int baseRevision = buf.readVarInt();
        int newRevision = buf.readVarInt();
        if (kind == 0) {
            List<SlotChange> changes = buf.readCollection(ArrayList::new, b -> new SlotChange(
                    b.readVarInt(),
                    b.readNullable(bb -> bb.readUtf(128)),
                    b.readNullable(bb -> bb.readUtf(128)),
                    b.readVarLong(),
                    readStackNullable((RegistryFriendlyByteBuf) b)));
            return new ContainerUpdate.SlotUpdate(key, baseRevision, newRevision, changes);
        } else {
            List<EntryChange> changes = buf.readCollection(ArrayList::new, b -> new EntryChange(
                    decodeStableStackKey((RegistryFriendlyByteBuf) b),
                    b.readVarLong(),
                    b.readVarLong(),
                    readStackNullable((RegistryFriendlyByteBuf) b)));
            return new ContainerUpdate.EntryUpdate(key, baseRevision, newRevision, changes);
        }
    }

    public static void encodeContainerKey(RegistryFriendlyByteBuf buf, ContainerKey key) {
        buf.writeByte(key.sourceType());
        buf.writeByte(key.kind());
        buf.writeResourceKey(key.dimension());
        buf.writeLong(key.pos().asLong());
        buf.writeNullable(key.backpackUuid(), (b, u) -> b.writeUUID(u));
    }

    public static ContainerKey decodeContainerKey(RegistryFriendlyByteBuf buf) {
        byte sourceType = buf.readByte();
        byte kind = buf.readByte();
        ResourceKey<Level> dimension = buf.readResourceKey(Registries.DIMENSION);
        BlockPosLike pos = BlockPosLike.of(buf.readLong());
        UUID backpackUuid = buf.readNullable(b -> b.readUUID());
        return new ContainerKey(sourceType, kind, dimension, pos.pos(), backpackUuid);
    }

    public static void encodeStableStackKey(RegistryFriendlyByteBuf buf, StableStackKey key) {
        buf.writeUtf(key.typeId().toString(), 128);
        buf.writeByteArray(key.serializedKey());
    }

    public static StableStackKey decodeStableStackKey(RegistryFriendlyByteBuf buf) {
        return new StableStackKey(
                ResourceLocation.parse(buf.readUtf(128)),
                buf.readByteArray());
    }

    // ======================================================================
    //  ItemStack nullable helpers（writeNullable 的 writer 参数固定为
    //  FriendlyByteBuf，而 ItemStack.STREAM_CODEC 需要 RegistryFriendlyByteBuf，
    // 因此自实现与 writeNullable 相同的 boolean + value 编码格式）
    // ======================================================================

    private static void writeStackNullable(RegistryFriendlyByteBuf buf, @Nullable ItemStack stack) {
        buf.writeBoolean(stack != null);
        if (stack != null) {
            ItemStack.STREAM_CODEC.encode(buf, stack);
        }
    }

    private static ItemStack readStackNullable(RegistryFriendlyByteBuf buf) {
        if (!buf.readBoolean()) return null;
        return ItemStack.STREAM_CODEC.decode(buf);
    }

    /** 保持 decode lambda 可读的小型持有者。 */
    private record BlockPosLike(net.minecraft.core.BlockPos pos) {
        static BlockPosLike of(long packed) {
            return new BlockPosLike(net.minecraft.core.BlockPos.of(packed));
        }
    }
}
