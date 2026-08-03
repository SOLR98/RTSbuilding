package com.rtsbuilding.rtsbuilding.client.storage;

/**
 * 客户端分类编码工具（与旧服务端页面分类格式兼容：
 * "all" / "mod|&lt;namespace&gt;"），供存储分类列表构建与过滤。
 */
public final class RtsPageSharedHelpersClient {

    public static final String CATEGORY_ALL = "all";
    public static final String CATEGORY_MOD_PREFIX = "mod|";

    private RtsPageSharedHelpersClient() {
    }

    /** 编码 mod 分类（"mod|" + namespace）。 */
    public static String encodeModCategory(String namespace) {
        return CATEGORY_MOD_PREFIX + namespace;
    }

    /** 从分类字符串提取 namespace（非 mod 分类返回 null）。 */
    public static String namespaceOf(String category) {
        if (category == null || !category.startsWith(CATEGORY_MOD_PREFIX)) return null;
        return category.substring(CATEGORY_MOD_PREFIX.length());
    }
}
