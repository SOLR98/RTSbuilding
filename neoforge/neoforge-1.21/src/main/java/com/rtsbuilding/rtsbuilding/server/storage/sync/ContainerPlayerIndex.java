package com.rtsbuilding.rtsbuilding.server.storage.sync;

import com.rtsbuilding.rtsbuilding.api.storage.ContainerKey;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 容器 → 绑定玩家索引，用于 delta 多播。
 *
 * <p>变更检测每个容器只执行一次，收集到的变更再按各玩家自己的消费指针
 * 分别序列化。本索引回答"容器 X 应该发给谁"，避免按玩家重复扫描 handler。
 *
 * <p>绑定关系由 sync 服务在注册/注销时维护（reindex 幂等），
 * 既有绑定代码保持零改动。
 */
public final class ContainerPlayerIndex {

    private static final Map<ContainerKey, Set<UUID>> containerToPlayers = new ConcurrentHashMap<>();
    private static final Map<UUID, Set<ContainerKey>> playerToContainers = new ConcurrentHashMap<>();

    private ContainerPlayerIndex() {
    }

    /** 为玩家注册给定容器 key 的绑定（幂等）。 */
    public static void bind(ServerPlayer player, Iterable<ContainerKey> keys) {
        UUID uuid = player.getUUID();
        Set<ContainerKey> owned = playerToContainers.computeIfAbsent(uuid, k -> new HashSet<>());
        synchronized (owned) {
            for (ContainerKey key : keys) {
                owned.add(key);
                containerToPlayers.computeIfAbsent(key, k -> new HashSet<>()).add(uuid);
            }
        }
    }

    /** 将玩家从单个容器解除绑定。 */
    public static void unbind(ServerPlayer player, ContainerKey key) {
        UUID uuid = player.getUUID();
        Set<ContainerKey> owned = playerToContainers.get(uuid);
        if (owned != null) {
            synchronized (owned) {
                owned.remove(key);
            }
        }
        Set<UUID> players = containerToPlayers.get(key);
        if (players != null) {
            players.remove(uuid);
        }
    }

    /** 将玩家绑定重建为精确给定的 key 集合。 */
    public static void reindex(ServerPlayer player, Iterable<ContainerKey> keys) {
        deindex(player);
        bind(player, keys);
    }

    /** 移除玩家全部绑定（登出 / 缓存释放）。 */
    public static void deindex(ServerPlayer player) {
        UUID uuid = player.getUUID();
        Set<ContainerKey> owned = playerToContainers.remove(uuid);
        if (owned != null) {
            synchronized (owned) {
                for (ContainerKey key : owned) {
                    Set<UUID> players = containerToPlayers.get(key);
                    if (players != null) {
                        players.remove(uuid);
                        if (players.isEmpty()) {
                            containerToPlayers.remove(key);
                        }
                    }
                }
                owned.clear();
            }
        }
    }

    /** 返回绑定到给定容器的玩家集合（不可变视图）。 */
    public static Set<UUID> getBoundPlayers(ContainerKey key) {
        Set<UUID> players = containerToPlayers.get(key);
        return players == null ? Set.of() : Set.copyOf(players);
    }

    /** 清理空容器条目（维护用，可选）。 */
    public static void prune() {
        containerToPlayers.entrySet().removeIf(e -> e.getValue().isEmpty());
    }
}
