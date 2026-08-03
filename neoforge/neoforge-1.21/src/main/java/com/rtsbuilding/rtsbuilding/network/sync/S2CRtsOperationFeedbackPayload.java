package com.rtsbuilding.rtsbuilding.network.sync;

import com.rtsbuilding.rtsbuilding.RtsbuildingMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import javax.annotation.Nullable;

/**
 * 轻量操作失败反馈包（权威操作兜底）。
 *
 * <p>客户端先行校验拦截常态错误（零网络），此包仅覆盖并发/竞态等罕见失败
 * 场景：服务端校验失败时回发，客户端据此提示 + 本地修正。
 */
public record S2CRtsOperationFeedbackPayload(
        byte kind,
        byte failureCode,
        @Nullable String detail
) implements CustomPacketPayload {

    // 操作类型
    public static final byte KIND_EXTRACT = 0;
    public static final byte KIND_INSERT = 1;
    public static final byte KIND_CRAFT = 2;
    public static final byte KIND_DROP = 3;
    public static final byte KIND_FLUID = 4;

    // 失败码
    public static final byte FAIL_PERMISSION = 0;
    public static final byte FAIL_EMPTY = 1;
    public static final byte FAIL_INSUFFICIENT = 2;
    public static final byte FAIL_CONTAINER_MISSING = 3;
    public static final byte FAIL_UNKNOWN = 4;

    public static final Type<S2CRtsOperationFeedbackPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(RtsbuildingMod.MODID, "s2c_rts_operation_feedback"));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static final StreamCodec<RegistryFriendlyByteBuf, S2CRtsOperationFeedbackPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeByte(p.kind());
                buf.writeByte(p.failureCode());
                buf.writeNullable(p.detail(), (b, s) -> b.writeUtf(s, 256));
            },
            buf -> new S2CRtsOperationFeedbackPayload(
                    buf.readByte(),
                    buf.readByte(),
                    buf.readNullable(b -> b.readUtf(256))));
}
