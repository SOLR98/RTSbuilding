package com.rtsbuilding.rtsbuilding.client.kernel;

/**
 * 存储同步数据层的事件总线契约。
 *
 * <p>UI 组件订阅后接收所有派发的 {@link StateEvent}（含对延迟注册订阅者的
 * 回放）；数据层与 {@link FeatureModule} 通知走同一个派发入口。
 */
public interface StateEventBus {

    /** 订阅 UI 监听器（接收后续全部派发 + 回放缓冲）。 */
    void subscribe(StateEventListener listener);

    /** 取消订阅 UI 监听器。 */
    void unsubscribe(StateEventListener listener);

    /** 向 FeatureModule、回放缓冲与 UI 监听器派发事件。 */
    void dispatch(StateEvent event);
}
