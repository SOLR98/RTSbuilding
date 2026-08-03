package com.rtsbuilding.rtsbuilding.api.storage;

/**
 * 同步协议携带的所有存储变更记录的密封基类。
 *
 * <p>{@code SlotChange} 由普通容器产生（槽位身份），{@code EntryChange}
 * 由键值存储产生（栈 key 身份）。两者都携带<b>绝对新值</b> —— 消费方直接
 * 覆盖而非做差值。
 */
public sealed interface Change permits SlotChange, EntryChange {
}
