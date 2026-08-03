package com.rtsbuilding.rtsbuilding.client.storage;

import com.rtsbuilding.rtsbuilding.RtsbuildingMod;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;

/**
 * 客户端数据层生命周期钩子（纯新增）。
 *
 * <p>离开服务器时释放仓库数据（RTS 开关不释放 —— 仓库存活于整个在线会话）。
 */
@EventBusSubscriber(modid = RtsbuildingMod.MODID, bus = EventBusSubscriber.Bus.GAME, value = Dist.CLIENT)
public final class RtsSyncClientEvents {

    private RtsSyncClientEvents() {
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        ClientStorageRepository.INSTANCE.clearAll();
    }
}
