package com.rtsbuilding.rtsbuilding.client.kernel;

/**
 * 面向 UI 的事件监听器契约。
 *
 * <p>非 {@link FeatureModule} 的 UI 组件（面板、屏幕）可通过
 * {@link StateEventBus#subscribe(StateEventListener)} 注册，以接收数据层
 * 派发的 {@link StateEvent}。
 *
 * <p>监听器在客户端线程被调用（与模块派发相同）。
 */
@FunctionalInterface
public interface StateEventListener {

    void onStateEvent(StateEvent event);
}
