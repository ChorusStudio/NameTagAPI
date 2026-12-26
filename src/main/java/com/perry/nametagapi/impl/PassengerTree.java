package com.perry.nametagapi.impl;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 客户端每次定位乘客都会在载具的乘客列表中查找下标，添加乘客也会复制整个列表。
 * 用零尺寸的空 TextDisplay 分层，让每个载具至多直接承载 64 个虚拟乘客。
 * 只在成员集合变化时重建，普通小组不分配中间实体。
 */
final class PassengerTree {
    private static final int FANOUT = 64;

    private record Branch(VirtualTextDisplay root, int[] children) {}

    private final List<Branch> branches = new ArrayList<>();

    int[] rebuild(Entity host, int[] members, List<Packet<? super ClientGamePacketListener>> packets,
                  IntArrayList removed) {
        int used = 0;
        int[] layer = members;
        while (layer.length > FANOUT) {
            int[] parents = new int[Math.ceilDiv(layer.length, FANOUT)];
            for (int i = 0; i < parents.length; i++, used++) {
                int start = i * FANOUT;
                int end = Math.min(start + FANOUT, layer.length);
                Branch previous = used < this.branches.size() ? this.branches.get(used) : null;
                VirtualTextDisplay root;
                if (previous == null) {
                    root = new VirtualTextDisplay((ServerLevel) host.level());
                    NameTagRegistry.registerFakeId(root.id);
                    packets.add(NameTagPackets.addDisplay(root.id, root.uuid, host.position()));
                } else {
                    root = previous.root();
                }
                parents[i] = root.id;
                if (previous != null && Arrays.equals(previous.children(), 0, previous.children().length,
                        layer, start, end)) continue;

                int[] children = Arrays.copyOfRange(layer, start, end);
                Branch branch = new Branch(root, children);
                if (previous == null) this.branches.add(branch);
                else this.branches.set(used, branch);
                packets.add(NameTagPackets.setPassengers(root.id, children));
            }
            layer = parents;
        }

        while (this.branches.size() > used) {
            int id = this.branches.removeLast().root().id;
            removed.add(id);
            NameTagRegistry.unregisterFakeId(id);
        }
        return layer;
    }

    void resend(ServerPlayer player, Packet<? super ClientGamePacketListener> mount) {
        if (this.branches.isEmpty()) {
            player.connection.send(mount);
            return;
        }
        // 自愈需要从叶到根重发完整乘客树，单独重挂最上层无法恢复断开的子树。
        var packets = new ArrayList<Packet<? super ClientGamePacketListener>>(this.branches.size() + 1);
        for (Branch branch : this.branches) {
            packets.add(NameTagPackets.setPassengers(branch.root().id, branch.children()));
        }
        packets.add(mount);
        NameTagPackets.send(player, packets);
    }

    void collectIds(IntArrayList removed) {
        for (Branch branch : this.branches) removed.add(branch.root().id);
    }

    void close() {
        for (Branch branch : this.branches) NameTagRegistry.unregisterFakeId(branch.root().id);
        this.branches.clear();
    }
}
