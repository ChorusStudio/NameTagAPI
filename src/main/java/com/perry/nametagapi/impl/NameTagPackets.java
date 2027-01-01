package com.perry.nametagapi.impl;

import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.mixin.EntityAccessor;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.EntityEvent;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.UUID;

/** 纯包构造，无状态。 */
public final class NameTagPackets {
    private NameTagPackets() {
    }

    private static final int INVISIBLE_MASK = 0x20;

    static SynchedEntityData.DataValue<Byte> invisibleFlags(byte flags) {
        return SynchedEntityData.DataValue.create(
                EntityAccessor.nametagapi$sharedFlags(),
                (byte) (flags | INVISIBLE_MASK)
        );
    }

    static ClientboundSetEntityDataPacket invisible(int id) {
        return new ClientboundSetEntityDataPacket(
                id, List.of(invisibleFlags((byte) 0))
        );
    }

    public static ClientboundAddEntityPacket addDisplay(int id, UUID uuid, Vec3 at) {
        return addDisplay(id, uuid, EntityType.TEXT_DISPLAY, at, 0, 0);
    }

    static ClientboundAddEntityPacket addDisplay(int id, UUID uuid, EntityType<?> type, Vec3 at,
                                                float yaw, float pitch) {
        return new ClientboundAddEntityPacket(
                id, uuid,
                at.x, at.y + NameTagConfig.SPAWN_Y_OFFSET, at.z,
                pitch, yaw, type, 0, Vec3.ZERO, yaw
        );
    }

    // 空的 TextDisplay 用作共享坐标锚点。它本身不是乘客，必须在正确的位置生成。
    static ClientboundAddEntityPacket addAnchor(int id, UUID uuid, Vec3 at) {
        return new ClientboundAddEntityPacket(id, uuid, at.x, at.y, at.z,
                0, 0, EntityType.TEXT_DISPLAY, 0, Vec3.ZERO, 0);
    }

    static ClientboundEntityPositionSyncPacket moveAnchor(int id, Vec3 at) {
        return new ClientboundEntityPositionSyncPacket(id, new PositionMoveRotation(at, Vec3.ZERO, 0, 0), false);
    }

    public static ClientboundRemoveEntitiesPacket removeEntities(int... ids) {
        return new ClientboundRemoveEntitiesPacket(ids);
    }

    /**
     * ClientboundSetPassengersPacket 的 vehicle / passengers 都是 private，
     * 也没有「自定义乘客数组」的公开构造器，所以只能「编码 → 解码」走一趟。
     * <p>
     * 这里复用一块线程本地的临时缓冲区，避免每次都新建 ByteBuf（出站包 hook 也会走到这）。
     */
    private static final ThreadLocal<FriendlyByteBuf> SCRATCH =
            ThreadLocal.withInitial(() -> new FriendlyByteBuf(Unpooled.buffer(64)));

    public static ClientboundSetPassengersPacket setPassengers(int vehicleId, int[] passengers) {
        FriendlyByteBuf buffer = SCRATCH.get();
        if (buffer.capacity() > 65536) {
            // 大组会反复编码较长的数组，保留中等大小的缓冲区。
            buffer.release();
            buffer = new FriendlyByteBuf(Unpooled.buffer(64));
            SCRATCH.set(buffer);
        }
        buffer.clear();
        buffer.writeVarInt(vehicleId);
        buffer.writeVarIntArray(passengers);
        return ClientboundSetPassengersPacket.STREAM_CODEC.decode(buffer);
    }

    static ClientboundEntityEventPacket totem(int entityId) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer(5));
        try {
            buffer.writeInt(entityId);
            buffer.writeByte(EntityEvent.PROTECTED_FROM_DEATH);
            return ClientboundEntityEventPacket.STREAM_CODEC.decode(buffer);
        } finally {
            buffer.release();
        }
    }

    // 标记只跟随这一份不可变分包，不会影响 send 回调中嵌套发送的其他包。
    static final class PassengerFreeBundle extends ClientboundBundlePacket {
        private PassengerFreeBundle(List<Packet<? super ClientGamePacketListener>> packets) {
            super(packets);
        }
    }

    static Packet<? super ClientGamePacketListener> batch(
            List<Packet<? super ClientGamePacketListener>> packets, int start, int end, boolean passengerFree) {
        if (end == start + 1) return packets.get(start);
        // 网络线程可能延后编码，不能把工作区交给它。
        var snapshot = List.copyOf(packets.subList(start, end));
        return passengerFree ? new PassengerFreeBundle(snapshot) : new ClientboundBundlePacket(snapshot);
    }
}
