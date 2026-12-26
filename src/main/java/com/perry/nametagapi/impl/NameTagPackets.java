package com.perry.nametagapi.impl;

import com.perry.nametagapi.NameTagConfig;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.UUID;

/** 纯包构造，无状态。 */
public final class NameTagPackets {
    private NameTagPackets() {
    }

    public static ClientboundAddEntityPacket addDisplay(int id, UUID uuid, Vec3 at) {
        return addDisplay(id, uuid, EntityTypes.TEXT_DISPLAY, at, 0, 0);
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
                0, 0, EntityTypes.TEXT_DISPLAY, 0, Vec3.ZERO, 0);
    }

    static ClientboundEntityPositionSyncPacket moveAnchor(int id, Vec3 at) {
        return new ClientboundEntityPositionSyncPacket(id, PositionPath.of(at), 0, 0, 0, false);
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

    public static ClientboundBundlePacket bundle(List<Packet<? super ClientGamePacketListener>> packets) {
        return new ClientboundBundlePacket(packets);
    }

    public static void send(ServerPlayer player, List<Packet<? super ClientGamePacketListener>> packets) {
        if (packets.size() > 1 && packets.size() <= BundlerInfo.BUNDLE_SIZE_LIMIT) {
            player.connection.send(bundle(List.copyOf(packets)));
            return;
        }
        int limit = BundlerInfo.BUNDLE_SIZE_LIMIT;
        for (int i = 0; i < packets.size(); i += limit) {
            int end = Math.min(i + limit, packets.size());
            if (end == i + 1) {
                player.connection.send(packets.get(i));
            } else {
                // 网络线程可能延后编码，不能把下一 tick 会清空的工作列表交给它。
                player.connection.send(bundle(List.copyOf(packets.subList(i, end))));
            }
        }
    }

    /**
     * 同一 tick 的多名观察者经常得到完全相同的数据包。只比较包对象身份，
     * 避免深比较 Component / ItemStack，也不会把不同高度或不同可见性的包混发。
     * 快照只在本轮 tick 内复用，网络编码期间始终只读。
     */
    static ClientboundBundlePacket sendShared(ServerPlayer player, List<Packet<? super ClientGamePacketListener>> packets,
                                              ClientboundBundlePacket previous, ClientboundBundlePacket alternate) {
        ClientboundBundlePacket batch;
        if (samePackets(packets, previous)) batch = previous;
        else if (samePackets(packets, alternate)) batch = alternate;
        else batch = bundle(List.copyOf(packets));
        player.connection.send(batch);
        return batch;
    }

    private static boolean samePackets(List<?> packets, ClientboundBundlePacket batch) {
        if (batch == null || !(batch.subPackets() instanceof List<?> other) || packets.size() != other.size()) return false;
        for (int i = 0; i < packets.size(); i++) {
            if (packets.get(i) != other.get(i)) return false;
        }
        return true;
    }
}
