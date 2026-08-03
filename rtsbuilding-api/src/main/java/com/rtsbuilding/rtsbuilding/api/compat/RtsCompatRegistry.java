package com.rtsbuilding.rtsbuilding.api.compat;

import com.rtsbuilding.rtsbuilding.api.storage.FluidStorageCacheProvider;
import com.rtsbuilding.rtsbuilding.api.storage.StorageCacheProvider;
import org.jetbrains.annotations.ApiStatus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@ApiStatus.NonExtendable
public final class RtsCompatRegistry {

    private static final List<RtsStorageNetworkProvider> storageProviders = new ArrayList<>();
    private static final List<RtsFluidNetworkProvider> fluidProviders = new ArrayList<>();
    private static final List<RtsBackpackProvider> backpackProviders = new ArrayList<>();
    private static final List<RtsIconResolver> iconResolvers = new ArrayList<>();
    private static final List<RtsQuestIntegration> questIntegrations = new ArrayList<>();
    private static final List<StorageCacheProvider> storageCacheProviders = new ArrayList<>();
    private static final List<FluidStorageCacheProvider> fluidStorageCacheProviders = new ArrayList<>();

    private RtsCompatRegistry() {}

    public static void register(RtsStorageNetworkProvider provider) {
        storageProviders.add(provider);
    }

    /** 注册键值存储缓存 provider（同步协议，纯新增 SPI）。 */
    public static void register(StorageCacheProvider provider) {
        storageCacheProviders.add(provider);
    }

    /** 注册流体存储缓存 provider（同步协议，纯新增 SPI）。 */
    public static void register(FluidStorageCacheProvider provider) {
        fluidStorageCacheProviders.add(provider);
    }

    public static void register(RtsFluidNetworkProvider provider) {
        fluidProviders.add(provider);
    }

    public static void register(RtsBackpackProvider provider) {
        backpackProviders.add(provider);
    }

    public static void register(RtsIconResolver resolver) {
        iconResolvers.add(resolver);
    }

    public static void register(RtsQuestIntegration integration) {
        questIntegrations.add(integration);
    }

    public static List<RtsStorageNetworkProvider> getStorageProviders() {
        return Collections.unmodifiableList(storageProviders);
    }

    public static List<StorageCacheProvider> getStorageCacheProviders() {
        return Collections.unmodifiableList(storageCacheProviders);
    }

    public static List<FluidStorageCacheProvider> getFluidStorageCacheProviders() {
        return Collections.unmodifiableList(fluidStorageCacheProviders);
    }

    public static List<RtsFluidNetworkProvider> getFluidProviders() {
        return Collections.unmodifiableList(fluidProviders);
    }

    public static List<RtsBackpackProvider> getBackpackProviders() {
        return Collections.unmodifiableList(backpackProviders);
    }

    public static List<RtsIconResolver> getIconResolvers() {
        return Collections.unmodifiableList(iconResolvers);
    }

    public static List<RtsQuestIntegration> getQuestIntegrations() {
        return Collections.unmodifiableList(questIntegrations);
    }
}
