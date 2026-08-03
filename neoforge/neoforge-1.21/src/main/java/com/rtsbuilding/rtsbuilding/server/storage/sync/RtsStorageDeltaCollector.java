package com.rtsbuilding.rtsbuilding.server.storage.sync;

import com.rtsbuilding.rtsbuilding.api.storage.*;
import com.rtsbuilding.rtsbuilding.network.sync.S2CRtsStorageSyncPayload;
import com.rtsbuilding.rtsbuilding.server.RtsServer;
import com.rtsbuilding.rtsbuilding.server.storage.session.RtsStorageSession;
import com.rtsbuilding.rtsbuilding.server.storage.session.RtsUiMemory;
import com.rtsbuilding.rtsbuilding.server.storage.state.RtsFunnelState;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;
import io.netty.buffer.Unpooled;

import java.util.*;

/**
 * 存储同步协议的每玩家增量收集器（区段侧）。
 *
 * <p>改造后职责收窄为<b>非容器区段</b>（linkedInfo/settings/quickSlots/
 * guiBindings/funnel）：
 * <ul>
 *   <li>主线程在脏标记置位时重建<b>不可变区段缓存</b>（读 session/uiMemory），
 *       并置位 {@link #pendingSectionFlags}（后台线程据此拼包）</li>
 *   <li>容器变更直接由 {@link RtsStorageSyncService} 写入共享
 *       {@link ContainerSyncState} 日志，后台线程按玩家窗口提取</li>
 * </ul>
 *
 * <p>打包工具（{@link #sendPayload} / {@link #probeSize}）保留 static，供后台线程调用。
 */
public final class RtsStorageDeltaCollector {

    // ── 区段位 ──
    public static final int FLAG_LINKED_INFO = 1;
    public static final int FLAG_SETTINGS = 2;
    public static final int FLAG_QUICK_SLOTS = 4;
    public static final int FLAG_GUI_BINDINGS = 8;
    public static final int FLAG_FUNNEL = 16;

    private boolean linkedInfoChanged;
    private boolean settingsChanged;
    private boolean quickSlotsFull;
    private final Set<Byte> quickSlotChanges = new HashSet<>();
    private boolean guiBindingsFull;
    private final Set<Byte> guiBindingChanges = new HashSet<>();
    private boolean funnelChanged;
    private boolean funnelTargetPresent;
    private long funnelTargetPacked;

    // ── 区段缓存（不可变对象，主线程重建、后台线程只读）──
    private volatile S2CRtsStorageSyncPayload.LinkedInfoSection cachedLinkedInfo;
    private volatile S2CRtsStorageSyncPayload.SettingsSection cachedSettings;
    private volatile S2CRtsStorageSyncPayload.QuickSlotsUpdate cachedQuickSlots;
    private volatile S2CRtsStorageSyncPayload.GuiBindingsUpdate cachedGuiBindings;
    private volatile S2CRtsStorageSyncPayload.FunnelUpdate cachedFunnel;
    private volatile int pendingSectionFlags;

    // ======================================================================
    //  收集接口（主线程调用）
    // ======================================================================

    public void markLinkedInfoDirty() {
        this.linkedInfoChanged = true;
    }

    public void markSettingsDirty() {
        this.settingsChanged = true;
    }

    public void markQuickSlotsFull() {
        this.quickSlotsFull = true;
        this.quickSlotChanges.clear();
    }

    public void markQuickSlotDirty(int slot) {
        if (slot < 0 || slot > 127) return;
        this.quickSlotChanges.add((byte) slot);
    }

    public void markGuiBindingsFull() {
        this.guiBindingsFull = true;
        this.guiBindingChanges.clear();
    }

    public void markGuiBindingDirty(int slot) {
        if (slot < 0 || slot > 127) return;
        this.guiBindingChanges.add((byte) slot);
    }

    public void markFunnelTargetDirty(BlockPos target) {
        this.funnelChanged = true;
        this.funnelTargetPresent = true;
        this.funnelTargetPacked = target.asLong();
    }

    public void markFunnelTargetCleared() {
        this.funnelChanged = true;
        this.funnelTargetPresent = false;
        this.funnelTargetPacked = 0L;
    }

    public boolean hasSectionChanges() {
        return this.linkedInfoChanged
                || this.settingsChanged
                || !this.quickSlotChanges.isEmpty()
                || this.quickSlotsFull
                || !this.guiBindingChanges.isEmpty()
                || this.guiBindingsFull
                || this.funnelChanged;
    }

    // ======================================================================
    //  区段缓存重建（主线程 tick，标记置位时调用）
    // ======================================================================

    /**
     * 重建所有已置位标记的区段缓存对象（不可变快照），并置位
     * {@link #pendingSectionFlags} 供后台线程拼包。
     *
     * @param force 全量 sync 时强制重建全部区段
     */
    public void refreshSections(ServerPlayer player, RtsStorageSession session, boolean force) {
        int flags = 0;
        if (force || this.linkedInfoChanged) {
            this.cachedLinkedInfo = buildLinkedInfo(player, session);
            this.linkedInfoChanged = false;
            flags |= FLAG_LINKED_INFO;
        }
        if (force || this.settingsChanged) {
            this.cachedSettings = new S2CRtsStorageSyncPayload.SettingsSection(
                    session.sessionFlags.autoStoreMinedDrops,
                    session.sessionFlags.useBdNetwork,
                    session.funnel.funnelEnabled);
            this.settingsChanged = false;
            flags |= FLAG_SETTINGS;
        }
        if (force || !this.quickSlotChanges.isEmpty() || this.quickSlotsFull) {
            this.cachedQuickSlots = buildQuickSlots(session.uiMemory, this.quickSlotsFull, this.quickSlotChanges);
            this.quickSlotsFull = false;
            this.quickSlotChanges.clear();
            flags |= FLAG_QUICK_SLOTS;
        }
        if (force || !this.guiBindingChanges.isEmpty() || this.guiBindingsFull) {
            this.cachedGuiBindings = buildGuiBindings(session.uiMemory, this.guiBindingsFull, this.guiBindingChanges);
            this.guiBindingsFull = false;
            this.guiBindingChanges.clear();
            flags |= FLAG_GUI_BINDINGS;
        }
        if (force || this.funnelChanged) {
            this.cachedFunnel = new S2CRtsStorageSyncPayload.FunnelUpdate(
                    this.funnelTargetPresent, this.funnelTargetPacked);
            this.funnelChanged = false;
            flags |= FLAG_FUNNEL;
        }
        if (flags != 0) {
            this.pendingSectionFlags |= flags;
        }
    }

    /** 是否有待发送区段（后台线程判定用）。 */
    public boolean hasPendingSections() {
        return this.pendingSectionFlags != 0;
    }

    /** 待发送区段位图（后台线程判定用）。 */
    public int pendingSectionFlags() {
        return this.pendingSectionFlags;
    }

    /** 取走待发送区段（后台线程消费；flags 清零，缓存对象保留供全量复用）。 */
    public SectionsSnapshot takeSections() {
        int flags = this.pendingSectionFlags;
        this.pendingSectionFlags = 0;
        return new SectionsSnapshot(flags,
                this.cachedLinkedInfo, this.cachedSettings, this.cachedQuickSlots,
                this.cachedGuiBindings, this.cachedFunnel);
    }

    /** 后台线程拼包所需的区段快照（不可变对象集合）。 */
    public record SectionsSnapshot(
            int flags,
            S2CRtsStorageSyncPayload.LinkedInfoSection linkedInfo,
            S2CRtsStorageSyncPayload.SettingsSection settings,
            S2CRtsStorageSyncPayload.QuickSlotsUpdate quickSlots,
            S2CRtsStorageSyncPayload.GuiBindingsUpdate guiBindings,
            S2CRtsStorageSyncPayload.FunnelUpdate funnel
    ) {
        public boolean isEmpty() {
            return flags == 0;
        }
    }

    // ======================================================================
    //  Flush（tick 末）
    // ======================================================================

    // ======================================================================
    //  打包 / 分包（后台线程调用）
    // ======================================================================

    /**
     * 序列化并发送一个包；序列化大小超过 {@code mtuThreshold} 时按容器列表
     * 分片。进度字段原样透传到每个分片（由全量同步驱动）。
     */
    public static void sendPayload(ServerPlayer player,
                                   List<ContainerUpdate> updates,
                                   S2CRtsStorageSyncPayload.LinkedInfoSection linkedInfo,
                                   S2CRtsStorageSyncPayload.SettingsSection settings,
                                   S2CRtsStorageSyncPayload.QuickSlotsUpdate quickSlots,
                                   S2CRtsStorageSyncPayload.GuiBindingsUpdate guiBindings,
                                   S2CRtsStorageSyncPayload.FunnelUpdate funnel,
                                   int sessionId,
                                   byte progressKind,
                                   int progressCurrent,
                                   int progressTotal,
                                   String progressName,
                                   int mtuThreshold) {
        if (player == null || player.connection == null) return;

        // 整包快速测大小（非容器区段放在最后一个分片）
        int probe = probeSize(updates, linkedInfo, settings, quickSlots, guiBindings, funnel);
        if (probe <= mtuThreshold || updates.size() <= 1) {
            sendOne(player, sessionId, 1, 0, progressKind, progressCurrent, progressTotal,
                    progressName, updates, linkedInfo, settings, quickSlots, guiBindings, funnel);
            return;
        }

        // 贪心分包：按容器大小把每个分片填到 MTU
        List<ContainerUpdate> remaining = new ArrayList<>(updates);
        List<List<ContainerUpdate>> fragments = new ArrayList<>();
        while (!remaining.isEmpty()) {
            List<ContainerUpdate> fragment = new ArrayList<>();
            int size = 0;
            Iterator<ContainerUpdate> it = remaining.iterator();
            while (it.hasNext()) {
                ContainerUpdate u = it.next();
                int uSize = probeSize(List.of(u), null, null, null, null, null);
                if (!fragment.isEmpty() && size + uSize > mtuThreshold) break;
                fragment.add(u);
                size += uSize;
                it.remove();
            }
            if (fragment.isEmpty()) {
                fragment.add(remaining.remove(0)); // 单个超大容器 —— 照发
            }
            fragments.add(fragment);
        }

        int total = fragments.size();
        for (int i = 0; i < total; i++) {
            boolean last = i == total - 1;
            sendOne(player, sessionId, total, i, progressKind, progressCurrent, progressTotal,
                    progressName, fragments.get(i),
                    last ? linkedInfo : null,
                    last ? settings : null,
                    last ? quickSlots : null,
                    last ? guiBindings : null,
                    last ? funnel : null);
        }
    }

    private static void sendOne(ServerPlayer player, int sessionId, int total, int index,
                                byte progressKind, int progressCurrent, int progressTotal,
                                String progressName, List<ContainerUpdate> updates,
                                S2CRtsStorageSyncPayload.LinkedInfoSection linkedInfo,
                                S2CRtsStorageSyncPayload.SettingsSection settings,
                                S2CRtsStorageSyncPayload.QuickSlotsUpdate quickSlots,
                                S2CRtsStorageSyncPayload.GuiBindingsUpdate guiBindings,
                                S2CRtsStorageSyncPayload.FunnelUpdate funnel) {
        PacketDistributor.sendToPlayer(player, new S2CRtsStorageSyncPayload(
                sessionId, total, index, progressKind, progressCurrent, progressTotal, progressName,
                updates, linkedInfo, settings, quickSlots, guiBindings, funnel));
    }

    /** 测量候选包的序列化大小（非容器区段一并传入以完整计算）。 */
    private static int probeSize(List<ContainerUpdate> updates,
                                 S2CRtsStorageSyncPayload.LinkedInfoSection linkedInfo,
                                 S2CRtsStorageSyncPayload.SettingsSection settings,
                                 S2CRtsStorageSyncPayload.QuickSlotsUpdate quickSlots,
                                 S2CRtsStorageSyncPayload.GuiBindingsUpdate guiBindings,
                                 S2CRtsStorageSyncPayload.FunnelUpdate funnel) {
        try {
            net.minecraft.server.MinecraftServer server = serverRef.get();
            net.minecraft.core.RegistryAccess registryAccess = server != null
                    ? server.registryAccess()
                    : net.minecraft.core.RegistryAccess.EMPTY;
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registryAccess);
            S2CRtsStorageSyncPayload probe = new S2CRtsStorageSyncPayload(
                    0, 1, 0, (byte) 0, 0, 0, null,
                    updates, linkedInfo, settings, quickSlots, guiBindings, funnel);
            S2CRtsStorageSyncPayload.STREAM_CODEC.encode(buf, probe);
            int size = buf.writerIndex();
            buf.release();
            return size;
        } catch (Exception e) {
            return Integer.MAX_VALUE;
        }
    }

    /** 服务端实例引用（tick 线程可安全读取；找不到时退回空注册表）。 */
    private static final java.util.concurrent.atomic.AtomicReference<net.minecraft.server.MinecraftServer> serverRef =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** 由 tick 驱动注册当前服务端实例（纯新增挂载，见 ServerTickOrchestrator）。 */
    public static void setServerRef(net.minecraft.server.MinecraftServer server) {
        serverRef.set(server);
    }

    // ======================================================================
    //  区段构建器
    // ======================================================================

    public static S2CRtsStorageSyncPayload.LinkedInfoSection buildLinkedInfo(ServerPlayer player, RtsStorageSession session) {
        var info = session.linkedStorageInfo;
        List<S2CRtsStorageSyncPayload.LinkedEntry> entries = new ArrayList<>();
        for (var ref : info.getAll()) {
            if (ref == null || ref.pos() == null) continue;
            String name = info.computeNameIfAbsent(ref, ignored -> ref.pos().toShortString());
            boolean worldAvailable = ref.dimension().equals(player.serverLevel().dimension())
                    && player.serverLevel().hasChunkAt(ref.pos());
            boolean invalid = ContainerAvailabilityTracker.INSTANCE.isInvalid(player.getUUID(), ref.pos());
            entries.add(new S2CRtsStorageSyncPayload.LinkedEntry(
                    ref.pos().asLong(),
                    ref.dimension().location().toString(),
                    name == null ? "" : name,
                    info.getMode(ref),
                    info.getPriority(ref),
                    "",
                    worldAvailable,
                    invalid));
        }
        return new S2CRtsStorageSyncPayload.LinkedInfoSection(entries);
    }

    public static S2CRtsStorageSyncPayload.QuickSlotsUpdate buildQuickSlotsPublic(ServerPlayer player, RtsStorageSession session) {
        return buildQuickSlots(session.uiMemory, true, Set.of());
    }

    public static S2CRtsStorageSyncPayload.GuiBindingsUpdate buildGuiBindingsPublic(ServerPlayer player, RtsStorageSession session) {
        return buildGuiBindings(session.uiMemory, true, Set.of());
    }

    private static S2CRtsStorageSyncPayload.QuickSlotsUpdate buildQuickSlots(RtsUiMemory uiMemory,
                                                                             boolean full, Set<Byte> changes) {
        List<S2CRtsStorageSyncPayload.QuickSlotEntry> entries = new ArrayList<>();
        if (full) {
            for (int i = 0; i < uiMemory.getQuickSlotCount(); i++) {
                String itemId = uiMemory.getQuickSlotItemId(i);
                ItemStack preview = uiMemory.getQuickSlotPreview(i);
                entries.add(new S2CRtsStorageSyncPayload.QuickSlotEntry((byte) i,
                        itemId.isEmpty() ? null : itemId,
                        preview == null || preview.isEmpty() ? null : preview));
            }
        } else {
            for (byte slot : changes) {
                int i = slot & 0xFF;
                String itemId = uiMemory.getQuickSlotItemId(i);
                ItemStack preview = uiMemory.getQuickSlotPreview(i);
                entries.add(new S2CRtsStorageSyncPayload.QuickSlotEntry(slot,
                        itemId.isEmpty() ? null : itemId,
                        preview == null || preview.isEmpty() ? null : preview));
            }
        }
        return new S2CRtsStorageSyncPayload.QuickSlotsUpdate(full, entries);
    }

    private static S2CRtsStorageSyncPayload.GuiBindingsUpdate buildGuiBindings(RtsUiMemory uiMemory,
                                                                               boolean full, Set<Byte> changes) {
        List<S2CRtsStorageSyncPayload.GuiBindingEntry> entries = new ArrayList<>();
        if (full) {
            for (int i = 0; i < uiMemory.getGuiBindingCount(); i++) {
                var binding = uiMemory.getGuiBinding(i);
                entries.add(new S2CRtsStorageSyncPayload.GuiBindingEntry((byte) i, toData(binding)));
            }
        } else {
            for (byte slot : changes) {
                int i = slot & 0xFF;
                var binding = uiMemory.getGuiBinding(i);
                entries.add(new S2CRtsStorageSyncPayload.GuiBindingEntry(slot, toData(binding)));
            }
        }
        return new S2CRtsStorageSyncPayload.GuiBindingsUpdate(full, entries);
    }

    private static S2CRtsStorageSyncPayload.GuiBindingData toData(com.rtsbuilding.rtsbuilding.server.storage.model.GuiBinding binding) {
        if (binding == null) return null;
        return new S2CRtsStorageSyncPayload.GuiBindingData(
                binding.pos().asLong(),
                binding.dimension().location().toString(),
                binding.label() == null ? "" : binding.label(),
                binding.itemId() == null ? "" : binding.itemId(),
                (byte) binding.face().get3DDataValue());
    }
}
