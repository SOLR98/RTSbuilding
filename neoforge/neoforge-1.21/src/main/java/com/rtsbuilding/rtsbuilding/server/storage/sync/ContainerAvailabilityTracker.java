package com.rtsbuilding.rtsbuilding.server.storage.sync;

import com.rtsbuilding.rtsbuilding.server.RtsServer;
import com.rtsbuilding.rtsbuilding.server.storage.handler.RtsLinkedCapabilities;
import com.rtsbuilding.rtsbuilding.server.storage.session.RtsStorageSession;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * 容器可用性检测（区块粒度，低频轮询）。
 *
 * <p>每 {@value #CHECK_INTERVAL_TICKS} tick 按<b>区块为单位</b>检测玩家链接容器：
 * <ul>
 *   <li>区块未加载 / 跨维度 → 跳过判定（正常离线，不提示、不标记）</li>
 *   <li>区块已加载：方块已被破坏（air）→ <b>自动解除绑定</b> + 提示一次</li>
 *   <li>区块已加载：方块仍在但能力暂时失败 → <b>invalid 标记</b>（经 linkedInfo
 *       区段下发，客户端 UI 警示）</li>
 * </ul>
 *
 * <p>状态表（玩家 → posPacked → 状态）主线程独占；{@link RtsStorageDeltaCollector#buildLinkedInfo}
 * 读取 invalid 状态输出到区段缓存。
 */
public final class ContainerAvailabilityTracker {

    private static final Logger LOG = LoggerFactory.getLogger("RtsAvailability");

    public static final ContainerAvailabilityTracker INSTANCE = new ContainerAvailabilityTracker();

    /** 检测间隔（tick，内部常量）。 */
    private static final int CHECK_INTERVAL_TICKS = 20;

    private static final byte STATE_AVAILABLE = 0;
    private static final byte STATE_INVALID = 1;

    private final Map<UUID, Map<Long, Byte>> playerStates = new HashMap<>();
    private long lastCheckTick;

    private ContainerAvailabilityTracker() {
    }

    /** 每 tick 由编排器调用（内部按间隔节流）。 */
    public void tick(MinecraftServer server) {
        if (server.getTickCount() - this.lastCheckTick < CHECK_INTERVAL_TICKS) return;
        this.lastCheckTick = server.getTickCount();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            try {
                checkPlayer(player);
            } catch (Exception e) {
                LOG.debug("Availability check failed for {}: {}", player.getName().getString(), e.getMessage());
            }
        }
    }

    /** 该玩家指定位置是否处于失效状态（linkedInfo 构建用；主线程调用）。 */
    public boolean isInvalid(UUID playerUuid, BlockPos pos) {
        Map<Long, Byte> states = this.playerStates.get(playerUuid);
        return states != null && states.getOrDefault(pos.asLong(), STATE_AVAILABLE) == STATE_INVALID;
    }

    /** 玩家登出/会话释放：清理状态。 */
    public void clearPlayer(UUID playerUuid) {
        this.playerStates.remove(playerUuid);
    }

    // ======================================================================
    //  检测
    // ======================================================================

    private void checkPlayer(ServerPlayer player) {
        RtsStorageSession session = RtsServer.get().session().getIfPresent(player);
        if (session == null) return;

        // 按区块分组（当前维度）
        Map<Long, List<BlockPos>> byChunk = new HashMap<>();
        for (var ref : session.linkedStorageInfo.getAll()) {
            if (ref == null || ref.pos() == null) continue;
            if (!player.serverLevel().dimension().equals(ref.dimension())) continue;
            long chunkKey = SectionPos.blockToSection(ref.pos().getX()) << 32
                    | (SectionPos.blockToSection(ref.pos().getZ()) & 0xFFFFFFFFL);
            byChunk.computeIfAbsent(chunkKey, k -> new ArrayList<>()).add(ref.pos());
        }
        if (byChunk.isEmpty()) return;

        Map<Long, Byte> states = this.playerStates.computeIfAbsent(player.getUUID(), k -> new HashMap<>());
        Set<Long> seen = new HashSet<>();

        for (var e : byChunk.entrySet()) {
            long chunkKey = e.getKey();
            int cx = (int) (chunkKey >> 32);
            int cz = (int) chunkKey;
            // 区块未加载 → 该区块全部容器跳过判定（正常离线）
            if (!player.serverLevel().hasChunkAt(cx, cz)) continue;

            for (BlockPos pos : e.getValue()) {
                long packed = pos.asLong();
                seen.add(packed);
                boolean accessible = isAccessible(player, pos);
                byte old = states.getOrDefault(packed, STATE_AVAILABLE);

                if (accessible) {
                    states.put(packed, STATE_AVAILABLE);
                } else if (old != STATE_INVALID) {
                    states.put(packed, STATE_INVALID);
                    // 处置分支：方块已被破坏 → 自动解绑 + 提示一次
                    if (isBlockGone(player, pos)) {
                        unlinkAndNotify(player, pos);
                    }
                    // 能力暂时失败（方块在）→ 保持 invalid 标记，经 linkedInfo 区段下发
                }
            }
        }

        // 清理已解绑/已失效不再链接的位置（避免状态表无限膨胀）
        states.keySet().removeIf(packed -> !seen.contains(packed));
    }

    /** 物品或流体任一能力可获取 → 容器可用。 */
    private static boolean isAccessible(ServerPlayer player, BlockPos pos) {
        try {
            return RtsLinkedCapabilities.findLinkedItemHandler(player, pos) != null
                    || RtsLinkedCapabilities.findFluidHandler(player, pos) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** 方块是否已被破坏（区块已加载前提下判断，air = 移除）。 */
    private static boolean isBlockGone(ServerPlayer player, BlockPos pos) {
        try {
            return player.serverLevel().getBlockState(pos).isAir();
        } catch (Exception e) {
            return false;
        }
    }

    /** 自动解除绑定 + 提示一次（含坐标显示名）。 */
    private static void unlinkAndNotify(ServerPlayer player, BlockPos pos) {
        String name = pos.toShortString();
        try {
            RtsStorageSession session = RtsServer.get().session().getIfPresent(player);
            if (session != null) {
                String display = session.linkedStorageInfo.computeNameIfAbsent(
                        new com.rtsbuilding.rtsbuilding.server.storage.model.LinkedStorageRef(
                                player.serverLevel().dimension(), pos),
                        ignored -> pos.toShortString());
                if (display != null && !display.isBlank()) name = display;
            }
        } catch (Exception ignored) {
        }
        player.sendSystemMessage(Component.literal(
                "§c[存储] 链接容器 " + name + " 已损坏，绑定已自动移除"));
        try {
            RtsServer.get().binding().unlinkStorage(player, pos);
        } catch (Exception e) {
            LOG.debug("Auto-unlink failed for {}: {}", pos, e.getMessage());
        }
    }
}
