package com.rtsbuilding.rtsbuilding.server.service.impl;

import com.rtsbuilding.rtsbuilding.network.storage.RtsStorageSort;
import com.rtsbuilding.rtsbuilding.network.storage.S2CRtsStorageDirtyPayload;
import com.rtsbuilding.rtsbuilding.server.progression.RtsFeature;
import com.rtsbuilding.rtsbuilding.server.progression.RtsProgressionManager;
import com.rtsbuilding.rtsbuilding.server.RtsServer;
import com.rtsbuilding.rtsbuilding.server.RtsService;

import com.rtsbuilding.rtsbuilding.server.service.resolver.RtsLinkedHandlerResolutionService;
import com.rtsbuilding.rtsbuilding.server.storage.RtsStorageBindings;
import com.rtsbuilding.rtsbuilding.server.storage.RtsStoragePageBuilder;
import com.rtsbuilding.rtsbuilding.server.storage.RtsStorageRecentEntries;
import com.rtsbuilding.rtsbuilding.server.storage.model.LinkedFluidHandler;
import com.rtsbuilding.rtsbuilding.server.storage.model.LinkedHandler;
import com.rtsbuilding.rtsbuilding.server.storage.resolver.RtsLinkedStorageResolver;
import com.rtsbuilding.rtsbuilding.server.storage.session.RtsStorageSession;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.List;

/**
 * {@link RtsPageServiceImpl} 的默认实现——处理远程储存浏览器的页面构建和刷新。
 *
 * <p>该实现类负责：
 * <ul>
 *   <li>接收并处理客户端的页面请求（搜索、排序、分类、分页）</li>
 *   <li>调用 {@link com.rtsbuilding.rtsbuilding.server.storage.RtsStoragePageBuilder} 构建页面数据</li>
 *   <li>通过 {@link com.rtsbuilding.rtsbuilding.server.service.resolver.RtsLinkedHandlerResolutionService} 注册缓存</li>
 *   <li>记录最近使用的物品到会话</li>
 *   <li>标记存储视图为脏以触发客户端刷新</li>
 * </ul>
 */
public final class RtsPageServiceImpl implements RtsService {

    private final RtsServer server = RtsServer.get();

    public void requestPage(ServerPlayer player, int page, String search, String category,
                            RtsStorageSort sort, boolean ascending) {
        RtsStorageSession session = player == null ? null : server.session().getIfPresent(player);
        boolean pinyinSearchEnabled = session != null && session.browser.pinyinSearchEnabled;
        List<String> localizedSearchMatches = session == null ? List.of() : List.copyOf(session.browser.localizedSearchMatches);
        int pageSize = session == null ? RtsStoragePageBuilder.DEFAULT_PAGE_SIZE : session.browser.pageSize;
        requestPage(player, page, search, category, sort, ascending,
                pageSize, pinyinSearchEnabled, localizedSearchMatches);
    }

    public void requestPage(ServerPlayer player, int page, String search, String category,
                            RtsStorageSort sort, boolean ascending, boolean pinyinSearchEnabled) {
        RtsStorageSession session = player == null ? null : server.session().getIfPresent(player);
        List<String> localizedSearchMatches = session == null ? List.of() : List.copyOf(session.browser.localizedSearchMatches);
        int pageSize = session == null ? RtsStoragePageBuilder.DEFAULT_PAGE_SIZE : session.browser.pageSize;
        requestPage(player, page, search, category, sort, ascending,
                pageSize, pinyinSearchEnabled, localizedSearchMatches);
    }

    public void requestPage(ServerPlayer player, int page, String search, String category,
                            RtsStorageSort sort, boolean ascending, int pageSize,
                            boolean pinyinSearchEnabled, List<String> localizedSearchMatches) {
        if (!RtsProgressionManager.canUse(player, RtsFeature.STORAGE_BROWSER)) {
            return;
        }
        RtsStorageSession session = server.session().getOrCreate(player);
        refreshMissingGuiBindingIcons(player, session);
        session.browser.search = search == null ? "" : search;
        session.browser.category = RtsStoragePageBuilder.normalizeCategory(category);
        session.browser.sort = sort == null ? RtsStorageSort.QUANTITY : sort;
        session.browser.ascending = ascending;
        session.browser.pageSize = RtsStoragePageBuilder.sanitizePageSize(pageSize);
        session.browser.pinyinSearchEnabled = pinyinSearchEnabled;
        session.browser.localizedSearchMatches.clear();
        session.browser.localizedSearchMatches.addAll(
                RtsStoragePageBuilder.sanitizeLocalizedSearchMatches(localizedSearchMatches));

        RtsLinkedStorageResolver.sanitizeSessionDimension(player, session);
        session.bdCache.handlerStale = true;
        session.bdCache.fluidHandlerStale = true;

        // 注册旧链路缓存（transfer/放置提取依赖 RtsAggregateStorage）
        List<LinkedHandler> activeHandlers = RtsLinkedStorageResolver.resolveLinkedHandlers(player, session);
        RtsLinkedHandlerResolutionService.registerStorageCaches(player, activeHandlers);

        // 新协议推送管线：注册 sync 缓存并触发全量推送（旧页面构建已移除，
        // 客户端条目一律由容器级推送 + 本地查询驱动）
        com.rtsbuilding.rtsbuilding.server.storage.sync.RtsStorageSyncService.INSTANCE.onPageRequested(player);
        server.session().saveToPlayerNbt(player, session);
    }

    public void markStorageViewDirty(ServerPlayer player, RtsStorageSession session) {
        // 旧链路脏标记已废弃：客户端由容器级 delta 推送驱动，无需脏轮询
    }

    public void recordRecentItem(RtsStorageSession session, String itemId, byte kind, long amount) {
        RtsStorageRecentEntries.recordRecentItem(session, itemId, kind, amount);
    }

    // ────────────────────────────────────────────────────────────────
    //  Internal helpers
    // ────────────────────────────────────────────────────────────────

    private void refreshMissingGuiBindingIcons(ServerPlayer player, RtsStorageSession session) {
        if (RtsStorageBindings.refreshMissingGuiBindingIcons(player, session)) {
            server.session().saveToPlayerNbt(player, session);
        }
    }

    private int sessionPageSize(ServerPlayer player) {
        RtsStorageSession session = player == null ? null : server.session().getIfPresent(player);
        return session == null ? RtsStoragePageBuilder.DEFAULT_PAGE_SIZE : session.browser.pageSize;
    }
}
