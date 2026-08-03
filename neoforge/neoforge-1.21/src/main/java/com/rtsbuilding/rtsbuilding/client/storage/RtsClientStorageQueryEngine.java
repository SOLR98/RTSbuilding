package com.rtsbuilding.rtsbuilding.client.storage;

import com.rtsbuilding.rtsbuilding.api.storage.StableStackKey;
import com.rtsbuilding.rtsbuilding.api.storage.StackKeyCodec;
import com.rtsbuilding.rtsbuilding.network.storage.RtsStorageSort;
import com.rtsbuilding.rtsbuilding.util.RtsPinyinSearch;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.material.Fluid;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidType;
import net.neoforged.neoforge.fluids.FluidUtil;

import java.util.*;
import java.util.function.Predicate;

/**
 * 客户端本地查询引擎（数据层，零网络往返）。
 *
 * <p>所有操作均为纯本地扫描：
 * <ul>
 *   <li>搜索：按 itemId / 本地化名称匹配（含拼音），命中则该 itemId 的全部变体行显示</li>
 *   <li>排序：数量 / 名称 / modid，同 itemId 变体相邻排列</li>
 *   <li>分类：可注入 itemId 过滤器（创造标签页映射由前端注入）</li>
 *   <li>分页：以变体行为单位</li>
 * </ul>
 *
 * <p>显示粒度定稿：每个变体（StableStackKey）独立成行，无折叠聚合。
 */
public final class RtsClientStorageQueryEngine {

    /** 变体行（平铺显示单位）。 */
    public record FlatEntry(
            StableStackKey key,
            String itemId,
            String label,
            ItemStack prototype,
            long count,
            long capacity
    ) {
    }

    /** 聚合行（itemId 粒度，当前 UI 显示形态：每 itemId 一行，总量 + 代表原型）。 */
    public record AggregatedEntry(
            String itemId,
            String namespace,
            String path,
            String label,
            ItemStack prototype,
            long count
    ) {
    }

    /** 流体行（fluidId 粒度：总量 + 总容量 + 桶原型，UI 渲染用）。 */
    public record FluidRow(
            String fluidId,
            String label,
            long amount,
            long capacity,
            String namespace,
            String path,
            ItemStack preview
    ) {
    }

    private final ClientStorageRepository repository;

    public RtsClientStorageQueryEngine(ClientStorageRepository repository) {
        this.repository = repository;
    }

    /**
     * 聚合行本地查询（保持现有 UI 显示形态：按 itemId 归并，不分变体）。
     *
     * @param search         搜索词（null/空 = 全部）
     * @param categoryFilter 分类过滤器（itemId → 是否命中；null = 不过滤）
     * @param sort           排序方式
     * @param ascending      是否升序
     * @param offset         分页偏移（聚合行为单位）
     * @param limit          每页行数（<=0 = 不限制）
     */
    public List<AggregatedEntry> queryAggregated(String search, Predicate<String> categoryFilter,
                                                 RtsStorageSort sort, boolean ascending,
                                                 int offset, int limit) {
        // 按 itemId 归并（总量 + 代表原型：第一个出现的非空原型）
        Map<String, long[]> totals = new HashMap<>();
        Map<String, ItemStack> prototypes = new LinkedHashMap<>();
        for (var e : repository.entryAmounts().entrySet()) {
            if (StackKeyCodec.isFluidKey(e.getKey())) continue;
            Long amount = e.getValue();
            if (amount == null || amount <= 0L) continue;
            ItemStack prototype = repository.entryPrototypes().get(e.getKey());
            if (prototype == null || prototype.isEmpty()) continue;
            String itemId = StackKeyCodecClient.itemIdOf(prototype);
            totals.computeIfAbsent(itemId, k -> new long[1])[0] += amount;
            prototypes.putIfAbsent(itemId, prototype);
        }

        List<AggregatedEntry> all = new ArrayList<>();
        for (var e : totals.entrySet()) {
            String itemId = e.getKey();
            long count = e.getValue()[0];
            ItemStack prototype = prototypes.get(itemId);
            if (categoryFilter != null && !categoryFilter.test(itemId)) continue;
            String label = buildLabel(prototype);
            if (!matchesSearch(itemId, label, search)) continue;
            int colon = itemId.indexOf(':');
            String namespace = colon > 0 ? itemId.substring(0, colon) : itemId;
            String path = colon > 0 ? itemId.substring(colon + 1) : itemId;
            all.add(new AggregatedEntry(itemId, namespace, path, label, prototype, count));
        }

        Comparator<AggregatedEntry> secondary = switch (sort) {
            case QUANTITY -> Comparator.comparingLong(AggregatedEntry::count);
            case NAME -> Comparator.comparing(AggregatedEntry::label, String::compareToIgnoreCase);
            case MOD -> Comparator.comparing(AggregatedEntry::namespace);
        };
        all.sort(ascending ? secondary : secondary.reversed());

        if (offset > 0 || (limit > 0 && offset + limit < all.size())) {
            if (offset > all.size()) return List.of();
            int end = limit > 0 ? Math.min(all.size(), offset + limit) : all.size();
            return all.subList(offset, end);
        }
        return all;
    }

    /**
     * 统计聚合行总数（分页用）。
     */
    public int countAggregated(String search, Predicate<String> categoryFilter) {
        Set<String> seen = new HashSet<>();
        for (var e : repository.entryAmounts().entrySet()) {
            if (StackKeyCodec.isFluidKey(e.getKey())) continue;
            Long amount = e.getValue();
            if (amount == null || amount <= 0L) continue;
            ItemStack prototype = repository.entryPrototypes().get(e.getKey());
            if (prototype == null || prototype.isEmpty()) continue;
            String itemId = StackKeyCodecClient.itemIdOf(prototype);
            if (!seen.add(itemId)) continue;
            if (categoryFilter != null && !categoryFilter.test(itemId)) continue;
            if (!matchesSearch(itemId, buildLabel(prototype), search)) continue;
        }
        return seen.size();
    }

    /**
     * 本地查询变体行列表。
     *
     * @param search         搜索词（null/空 = 全部）
     * @param categoryFilter 分类过滤器（itemId → 是否命中；null = 不过滤）
     * @param sort           排序方式
     * @param ascending      是否升序（数量/名称/modid 均适用）
     * @param offset         分页偏移（变体行为单位）
     * @param limit          每页行数（<=0 = 不限制）
     */
    public List<FlatEntry> query(String search, Predicate<String> categoryFilter,
                                 RtsStorageSort sort, boolean ascending,
                                 int offset, int limit) {
        List<FlatEntry> all = new ArrayList<>();

        // 变体行数据源：条目聚合（绝对值，跨容器）
        for (var e : repository.entryAmounts().entrySet()) {
            StableStackKey key = e.getKey();
            if (StackKeyCodec.isFluidKey(key)) continue;
            Long count = e.getValue();
            if (count == null || count <= 0L) continue;
            ItemStack prototype = repository.entryPrototypes().get(key);
            if (prototype == null || prototype.isEmpty()) continue;

            String itemId = StackKeyCodecClient.itemIdOf(prototype);
            if (categoryFilter != null && !categoryFilter.test(itemId)) continue;

            String label = buildLabel(prototype);
            if (!matchesSearch(itemId, label, search)) continue;

            long capacity = repository.entryCapacities().getOrDefault(key, 0L);
            all.add(new FlatEntry(key, itemId, label, prototype, count, capacity));
        }

        // 排序：先 itemId（保证同 itemId 变体相邻），再按 sort 次级键
        Comparator<FlatEntry> primary = Comparator.comparing(FlatEntry::itemId);
        Comparator<FlatEntry> secondary = switch (sort) {
            case QUANTITY -> Comparator.comparingLong(FlatEntry::count);
            case NAME -> Comparator.comparing(FlatEntry::label, String::compareToIgnoreCase);
            case MOD -> Comparator.comparing(f -> namespaceOf(f.itemId));
        };
        if (sort == RtsStorageSort.QUANTITY) {
            // 数量排序默认降序（多的在前）；升序时反转
            secondary = ascending ? secondary : secondary.reversed();
        } else {
            secondary = ascending ? secondary : secondary.reversed();
        }
        Comparator<FlatEntry> comparator = primary.thenComparing(secondary);
        all.sort(comparator);

        // 分页（变体行为单位）
        if (offset > 0 || (limit > 0 && offset + limit < all.size())) {
            if (offset > all.size()) return List.of();
            int end = limit > 0 ? Math.min(all.size(), offset + limit) : all.size();
            return all.subList(offset, end);
        }
        return all;
    }

    /**
     * 统计变体行总数（分页用）。
     */
    public int count(String search, Predicate<String> categoryFilter) {
        int count = 0;
        for (var e : repository.entryAmounts().entrySet()) {
            StableStackKey key = e.getKey();
            if (StackKeyCodec.isFluidKey(key)) continue;
            Long amount = e.getValue();
            if (amount == null || amount <= 0L) continue;
            ItemStack prototype = repository.entryPrototypes().get(key);
            if (prototype == null || prototype.isEmpty()) continue;
            String itemId = StackKeyCodecClient.itemIdOf(prototype);
            if (categoryFilter != null && !categoryFilter.test(itemId)) continue;
            if (!matchesSearch(itemId, buildLabel(prototype), search)) continue;
            count++;
        }
        return count;
    }

    /**
     * 流体行本地查询（fluidId 粒度聚合行：总量 + 总容量 + 桶原型）。
     * label/preview 在主线程构建（渲染数据）。
     */
    public List<FluidRow> queryFluids(String search, RtsStorageSort sort, boolean ascending,
                                      int offset, int limit) {
        Map<String, long[]> totals = new HashMap<>();
        Map<String, ItemStack> previews = new LinkedHashMap<>();
        for (var e : repository.entryAmounts().entrySet()) {
            StableStackKey key = e.getKey();
            if (!StackKeyCodec.isFluidKey(key)) continue;
            Long amount = e.getValue();
            if (amount == null || amount <= 0L) continue;
            String fluidId = StackKeyCodec.fluidIdOf(key);
            if (fluidId == null) continue;
            long[] t = totals.computeIfAbsent(fluidId, k -> new long[2]);
            t[0] += amount;
            t[1] += repository.entryCapacities().getOrDefault(key, 0L);
            ItemStack proto = repository.entryPrototypes().get(key);
            if ((proto == null || proto.isEmpty()) && !previews.containsKey(fluidId)) {
                previews.put(fluidId, buildBucketPreview(fluidId));
            } else if (proto != null && !proto.isEmpty()) {
                previews.putIfAbsent(fluidId, proto);
            }
        }

        List<FluidRow> all = new ArrayList<>();
        for (var e : totals.entrySet()) {
            String fluidId = e.getKey();
            long[] t = e.getValue();
            if (t[0] <= 0L) continue;
            int colon = fluidId.indexOf(':');
            String namespace = colon > 0 ? fluidId.substring(0, colon) : fluidId;
            String path = colon > 0 ? fluidId.substring(colon + 1) : fluidId;
            String label = buildFluidLabel(fluidId);
            if (!matchesSearch(fluidId, label, search)) continue;
            ItemStack preview = previews.get(fluidId);
            all.add(new FluidRow(fluidId, label, t[0], t[1], namespace, path,
                    preview == null ? ItemStack.EMPTY : preview));
        }

        Comparator<FluidRow> secondary = switch (sort) {
            case QUANTITY -> Comparator.comparingLong(FluidRow::amount);
            case NAME -> Comparator.comparing(FluidRow::label, String::compareToIgnoreCase);
            case MOD -> Comparator.comparing(FluidRow::namespace);
        };
        all.sort(ascending ? secondary : secondary.reversed());

        if (offset > 0 || (limit > 0 && offset + limit < all.size())) {
            if (offset > all.size()) return List.of();
            int end = limit > 0 ? Math.min(all.size(), offset + limit) : all.size();
            return all.subList(offset, end);
        }
        return all;
    }

    /** 统计流体行总数（分页用）。 */
    public int countFluids(String search) {
        Set<String> seen = new HashSet<>();
        for (var e : repository.entryAmounts().entrySet()) {
            StableStackKey key = e.getKey();
            if (!StackKeyCodec.isFluidKey(key)) continue;
            Long amount = e.getValue();
            if (amount == null || amount <= 0L) continue;
            String fluidId = StackKeyCodec.fluidIdOf(key);
            if (fluidId == null || !seen.add(fluidId)) continue;
            if (!matchesSearch(fluidId, buildFluidLabel(fluidId), search)) continue;
        }
        return seen.size();
    }

    // ======================================================================
    //  内部工具
    // ======================================================================

    /** 搜索匹配：itemId 或本地化名称包含查询词（含拼音匹配）。 */
    private static boolean matchesSearch(String itemId, String label, String search) {
        if (search == null || search.isBlank()) return true;
        String q = search.trim().toLowerCase(Locale.ROOT);
        if (itemId.toLowerCase(Locale.ROOT).contains(q)) return true;
        if (label.toLowerCase(Locale.ROOT).contains(q)) return true;
        return RtsPinyinSearch.contains(label, search);
    }

    /** 构建变体行显示名（本地化 + 变体后缀描述）。 */
    private static String buildLabel(ItemStack prototype) {
        try {
            String name = prototype.getHoverName().getString();
            return name;
        } catch (Exception e) {
            return prototype.getItem().getDescriptionId();
        }
    }

    /** 构建流体显示名（本地化）。 */
    private static String buildFluidLabel(String fluidId) {
        ResourceLocation id = ResourceLocation.tryParse(fluidId);
        if (id == null || !BuiltInRegistries.FLUID.containsKey(id)) return fluidId;
        Fluid fluid = BuiltInRegistries.FLUID.get(id);
        if (fluid == null) return fluidId;
        try {
            FluidStack stack = new FluidStack(fluid, FluidType.BUCKET_VOLUME);
            return fluid.getFluidType().getDescription(stack).getString();
        } catch (Exception e) {
            return fluidId;
        }
    }

    /** 构建桶预览（主线程；失败返回 EMPTY）。 */
    private static ItemStack buildBucketPreview(String fluidId) {
        ResourceLocation id = ResourceLocation.tryParse(fluidId);
        if (id == null || !BuiltInRegistries.FLUID.containsKey(id)) return ItemStack.EMPTY;
        Fluid fluid = BuiltInRegistries.FLUID.get(id);
        if (fluid == null) return ItemStack.EMPTY;
        try {
            return FluidUtil.getFilledBucket(new FluidStack(fluid, FluidType.BUCKET_VOLUME));
        } catch (Exception e) {
            return ItemStack.EMPTY;
        }
    }

    private static String namespaceOf(String itemId) {
        int colon = itemId.indexOf(':');
        return colon > 0 ? itemId.substring(0, colon) : itemId;
    }

    /** 客户端 itemId 提取（与共享 codec 同语义，避免依赖 api 工具造成环）。 */
    private static final class StackKeyCodecClient {
        static String itemIdOf(ItemStack stack) {
            if (stack == null || stack.isEmpty()) return "";
            return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        }
    }
}
