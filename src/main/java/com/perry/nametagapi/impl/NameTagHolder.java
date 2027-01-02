package com.perry.nametagapi.impl;

import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.api.*;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 服务端线程拥有定义和视图。只有已发布的乘客表可供跨线程读取。 */
final class NameTagHolder {
    private static final int[] EMPTY = new int[0];
    private static final Comparator<NameTagSlot.View> BY_PRIORITY =
            (a, b) -> Integer.compare(b.priority, a.priority);

    final Entity host;
    final LinkedHashMap<Identifier, NameTagSlot> slots = new LinkedHashMap<>();
    private NameTagSlot[] orderedSlots;
    private final Map<UUID, Viewer> viewers = new LinkedHashMap<>();
    private final Map<UUID, Mount> published = new ConcurrentHashMap<>();
    private final ArrayList<Viewer> round = new ArrayList<>();
    private final ArrayList<Packet<? super ClientGamePacketListener>> outgoing = new ArrayList<>();
    FollowMode followMode = FollowMode.AUTO;
    private VirtualTextDisplay anchor;
    private int anchorUsers;
    private Vec3 base;
    private Set<DisplayGroupState> following;
    private boolean suspended;

    private record Mount(ServerPlayer player, int[] direct) {}

    NameTagHolder(Entity host) {
        this.host = host;
    }

    Map<Identifier, Tag> tags() {
        var result = LinkedHashMap.<Identifier, Tag>newLinkedHashMap(slots.size());
        slots.forEach((id, slot) -> result.put(id, slot.tag));
        return Collections.unmodifiableMap(result);
    }

    int[] passengersFor(ServerPlayer player, int vehicle) {
        Mount mount = published.get(player.getUUID());
        return mount != null && mount.player == player && vehicle == host.getId() ? mount.direct : EMPTY;
    }

    void attach(Identifier id, Tag tag) {
        NameTagSlot existing = slots.get(id);
        if (existing == null) {
            slots.put(id, new NameTagSlot(id, tag));
            orderedSlots = null;
        } else {
            existing.tag = tag;
        }
    }

    void detach(Identifier id) {
        NameTagSlot removed = slots.remove(id);
        if (removed != null) {
            removed.index = -1;
            orderedSlots = null;
        }
        if (slots.isEmpty()) followMode = FollowMode.AUTO;
    }

    boolean disposable() {
        if (!slots.isEmpty()) return false;
        for (Viewer viewer : viewers.values()) if (viewer.ids.length != 0) return false;
        return true;
    }

    void addObserver(ServerPlayer player) {
        if (suspended) return;
        Viewer old = viewers.get(player.getUUID());
        if (old != null) {
            if (old.player == player && old.level == player.level() && old.connection == player.connection) return;
            removeObserver(old.player, old.connection == player.connection && old.level == player.level());
        }
        viewers.put(player.getUUID(), new Viewer(player));
    }

    private Viewer viewerFor(ServerPlayer player) {
        Viewer viewer = viewers.get(player.getUUID());
        return viewer != null && viewer.player == player ? viewer : null;
    }

    void removeObserver(ServerPlayer player, boolean send) {
        Viewer viewer = viewerFor(player);
        if (viewer == null) return;
        viewers.remove(player.getUUID());
        published.remove(player.getUUID());
        viewer.removed = true;
        viewer.cleanup = send;
        if (!viewer.preparing && !viewer.sending) viewer.evict(0);
    }

    void syncObserversFrom(Collection<ServerPlayer> tracked) {
        for (ServerPlayer player : tracked) {
            if (!NameTagRegistry.pairingBlocked(host, player)) addObserver(player);
        }
    }

    void replaceObservers(Set<ServerPlayer> tracked) {
        for (Viewer viewer : List.copyOf(viewers.values())) {
            if (!tracked.contains(viewer.player) || NameTagRegistry.pairingBlocked(host, viewer.player)) {
                removeObserver(viewer.player, true);
            }
        }
        syncObserversFrom(tracked);
    }

    void suspend(boolean send) {
        suspended = true;
        for (Viewer viewer : List.copyOf(viewers.values())) removeObserver(viewer.player, send);
    }

    void collect() {
        // 原版不会向玩家配对自身。本人作为候选观察者，各槽独立决定是否接收。
        if (host instanceof ServerPlayer self && self.connection != null && self.connection.player == self) {
            addObserver(self);
        }
        // 在任何求值和失效清理回调之前固定本轮观察者。addAll 会额外复制一份数组。
        for (Viewer viewer : viewers.values()) round.add(viewer);
    }

    void prepare(int tick) {
        if (round.isEmpty()) return;
        if (orderedSlots == null) {
            orderedSlots = slots.values().toArray(NameTagSlot[]::new);
            for (int i = 0; i < orderedSlots.length; i++) orderedSlots[i].index = i;
            for (Viewer viewer : viewers.values()) viewer.reindex();
        }
        for (int i = 0; i < round.size(); i++) {
            Viewer viewer = round.get(i);
            if (!viewer.valid()) {
                if (!viewer.removed) removeObserver(viewer.player, true);
                continue;
            }
            viewer.preparing = true;
            try {
                viewer.prepare(tick);
            } finally {
                viewer.preparing = false;
            }
            if (viewer.removed) viewer.evict(0);
        }
        for (NameTagSlot slot : orderedSlots) slot.refresh = false;
    }

    // 所有业务回调结束后统一采样。固定组只处理一次，不重新遍历观察者。
    void sample(int tick) {
        if (round.isEmpty()) return;
        base = FollowStrategy.usePosition(host, followMode) ? FollowStrategy.anchorPosition(host) : null;
        if (following == null || following.isEmpty()) return;
        var pose = new PlayerPose();
        for (var group : following) group.resolve(pose, (ServerPlayer) host, base, tick);
    }

    void dispatch(boolean reassert) {
        for (int i = 0; i < round.size(); i++) {
            Viewer viewer = round.get(i);
            if (!viewer.valid()) {
                if (!viewer.removed) removeObserver(viewer.player, true);
                continue;
            }
            viewer.sending = true;
            try {
                viewer.send(reassert);
            } catch (RuntimeException | Error failure) {
                viewer.invalidate(outgoing);
                throw failure;
            } finally {
                viewer.sending = false;
                outgoing.clear();
            }
        }
    }

    void finish() {
        round.clear();
        base = null;
        if (following != null) following.clear();
        if (viewers.isEmpty()) outgoing.trimToSize();
    }

    void invalidateAll() {
        published.clear();
        for (Viewer viewer : viewers.values()) viewer.invalidate(List.of());
    }

    record Inspection(ServerPlayer viewer, NameTagSlot.View view) {}

    // 仅在管理员查询时选取每个槽的一个已提交视图，不重新调用下游回调。
    Map<NameTagSlot, Inspection> inspect(ServerPlayer preferred) {
        var result = new HashMap<NameTagSlot, Inspection>();
        for (Viewer viewer : viewers.values()) {
            if (!viewer.valid()) continue;
            for (var view : viewer.committed) {
                if (!view.isCurrent()) continue;
                var group = view.committedGroup();
                if (group != null && group.size() == 0) continue;
                if (viewer.player == preferred || !result.containsKey(view.slot())) {
                    result.put(view.slot(), new Inspection(viewer.player, view));
                }
            }
        }
        return result;
    }

    Map<Identifier, List<DisplayMember>> visible(ServerPlayer player) {
        Viewer viewer = viewerFor(player);
        if (viewer == null || viewer.committed.isEmpty() || !viewer.canQuery()) return Map.of();
        var result = new LinkedHashMap<Identifier, List<DisplayMember>>();
        for (var view : viewer.committed) {
            var members = view.snapshot();
            if (!members.isEmpty()) result.put(view.slot().id, members);
        }
        return Collections.unmodifiableMap(result);
    }

    boolean playTotemEffect(ServerPlayer player, Identifier id, String key) {
        Viewer viewer = viewerFor(player);
        if (viewer == null || viewer.sending || viewer.committed.isEmpty() || !viewer.canQuery()) return false;
        var slot = slots.get(id);
        if (slot == null || slot.index < 0 || viewer.views == null) return false;
        var view = viewer.views[slot.index];
        if (view == null) return false;
        int target = view.entityId(key);
        if (target == -1) return false;
        player.connection.send(NameTagPackets.totem(target));
        return true;
    }

    private void releaseAnchor() {
        if (--anchorUsers == 0) {
            NameTagRegistry.unregisterFakeId(anchor.id);
            anchor = null;
        }
    }

    private final class Viewer {
        final ServerPlayer player;
        final ServerLevel level;
        final ServerGamePacketListenerImpl connection;
        NameTagSlot.View[] views;
        int viewCount;
        final PassengerTree tree = new PassengerTree();
        ArrayList<NameTagSlot.View> committed = new ArrayList<>(2);
        ArrayList<NameTagSlot.View> target = new ArrayList<>(2);
        int[] ids = EMPTY;
        int[] direct = EMPTY;
        boolean position;
        Vec3 lastPosition;
        // 准备和分发期间都延后释放。仅分发期间客户端可能处在两个布局之间。
        boolean preparing;
        boolean sending;
        boolean checkingTracking;
        boolean removed;
        boolean cleanup;
        int count;
        boolean needsAppend;

        Viewer(ServerPlayer player) {
            this.player = player;
            level = (ServerLevel) player.level();
            connection = player.connection;
            if (orderedSlots != null) views = new NameTagSlot.View[orderedSlots.length];
        }

        void reindex() {
            views = new NameTagSlot.View[orderedSlots.length];
            // 摘除的旧槽仍由 committed 持有，撤下完成后才能释放。
            for (int i = 0; i < committed.size(); i++) {
                var view = committed.get(i);
                int index = view.slot().index;
                if (index >= 0) views[index] = view;
            }
        }

        boolean valid() {
            return !removed && !suspended && !host.isRemoved() && !player.isRemoved()
                    && host.level() == level && player.level() == level && player.connection == connection
                    && connection != null && connection.player == player;
        }

        boolean canQuery() {
            if (!valid() || checkingTracking) return false;
            if (!FollowStrategy.needsObserverSync(host)) return true;
            // broadcastToPlayer 可被其他模组覆盖，可能重入查询或解除追踪。
            checkingTracking = true;
            try {
                return NameTagRegistry.stillTrackingSpecialHost(host, player) && valid();
            } finally {
                checkingTracking = false;
            }
        }

        void prepare(int tick) {
            count = 0;
            needsAppend = false;
            viewCount = committed.size();
            for (int i = 0; i < orderedSlots.length; i++) {
                NameTagSlot slot = orderedSlots[i];
                if (!slot.visible(host, player)) continue;
                var view = views[i];
                if (view == null) {
                    views[i] = view = slot.new View();
                    viewCount++;
                }
                if (view.prepare(host, player, tick)) target.add(view);
            }
            target.sort(BY_PRIORITY);
            double cursor = NameTagConfig.VANILLA_NAMETAG_GAP;
            for (int i = 0; i < target.size(); i++) {
                var view = target.get(i);
                if (view.size() == 0) continue;
                if (!view.layout(host, player, cursor)) {
                    target.remove(i--);
                    continue;
                }
                var group = view.followGroup();
                if (group != null) {
                    if (following == null) following = new HashSet<>();
                    following.add(group);
                }
                count += view.size();
                cursor += view.height;
                needsAppend |= view.needsAppend();
            }
        }

        void releaseViews(boolean all) {
            for (int i = 0; i < committed.size(); i++) {
                var view = committed.get(i);
                if (view.slot().index < 0) view.close();
            }
            if (views == null) return;
            for (int i = 0; i < views.length; i++) {
                var view = views[i];
                if (view != null && (all || !view.selected)) {
                    // 重建索引前断开追踪时，旧数组还可能含有已摘除的槽。
                    if (view.slot().index >= 0) view.close();
                    views[i] = null;
                }
            }
        }

        void commit() {
            if (viewCount != target.size()) releaseViews(false);
            for (int i = 0; i < target.size(); i++) target.get(i).commit();
            committed.clear();
            var temp = committed;
            committed = target;
            target = temp;
        }

        int[] flatten() {
            if (count == 0) return EMPTY;
            int[] next = new int[count];
            int offset = 0;
            for (int i = 0; i < target.size(); i++) offset = target.get(i).writeIds(next, offset);
            return next;
        }

        ClientboundSetPassengersPacket mount(boolean anchored, int[] members) {
            if (anchored) return NameTagPackets.setPassengers(anchor.id, members);
            List<Entity> real = host.getPassengers();
            if (real.isEmpty()) return NameTagPackets.setPassengers(host.getId(), members);
            int[] all = new int[real.size() + members.length];
            for (int i = 0; i < real.size(); i++) all[i] = real.get(i).getId();
            System.arraycopy(members, 0, all, real.size(), members.length);
            return NameTagPackets.setPassengers(host.getId(), all);
        }

        /** 根挂载在所有生成、子树与旧根解绑之后。普通包直到该分包返回才能引用新根。 */
        void send(boolean reassert) {
            boolean anchored = base != null && count != 0;
            if (anchored) {
                if (!position) {
                    if (anchor == null) {
                        anchor = new VirtualTextDisplay(level);
                        NameTagRegistry.registerFakeId(anchor.id);
                    }
                    outgoing.add(NameTagPackets.addAnchor(anchor.id, anchor.uuid, base));
                    outgoing.add(NameTagPackets.invisible(anchor.id));
                } else if (!base.equals(lastPosition)) {
                    outgoing.add(NameTagPackets.moveAnchor(anchor.id, base));
                }
            }
            lastPosition = base;
            boolean spawned = false;
            if (needsAppend) {
                for (int i = 0; i < target.size(); i++) spawned |= target.get(i).append(outgoing, host);
            }
            // 到这里仅有生成、移动和元数据。所有乘客包都在下面的挂载阶段追加。
            int passengerFreeEnd = outgoing.size();
            // 成员身份唯一。数量相同且没有新增时，换源和重排都不需要重挂。
            boolean changed = spawned || count != ids.length;
            ClientboundSetPassengersPacket root = null;
            if (changed || anchored != position) {
                int[] next = changed ? flatten() : ids;
                IntArrayList obsolete = new IntArrayList();
                if (changed) {
                    for (int i = 0; i < committed.size(); i++) committed.get(i).collectRemoved(obsolete);
                }
                if (ids.length > 0 && (anchored != position || next.length == 0)) {
                    published.remove(player.getUUID());
                    outgoing.add(mount(position, EMPTY));
                }
                int[] roots = changed ? tree.rebuild(host, next, outgoing, obsolete) : direct;
                if (next.length != 0 && (position != anchored || !Arrays.equals(direct, roots))) {
                    root = mount(anchored, roots);
                    outgoing.add(root);
                }
                if (!position && anchored) anchorUsers++;
                if (position && !anchored) {
                    obsolete.add(anchor.id);
                    releaseAnchor();
                }
                if (!obsolete.isEmpty()) outgoing.add(NameTagPackets.removeEntities(obsolete.toIntArray()));
                ids = next;
                direct = roots;
                position = anchored;
            }
            if (reassert && ids.length != 0 && root == null) {
                tree.appendMounts(outgoing);
                root = mount(position, direct);
                outgoing.add(root);
            }
            sendBatches(root, passengerFreeEnd);
        }

        void sendBatches(ClientboundSetPassengersPacket root, int passengerFreeEnd) {
            for (int start = 0; start < outgoing.size();) {
                int end = Math.min(start + BundlerInfo.BUNDLE_SIZE_LIMIT, outgoing.size());
                boolean passengerFree = end <= passengerFreeEnd;
                var batch = NameTagPackets.batch(outgoing, start, end, passengerFree);
                boolean publishes = !passengerFree && root != null && !position && outgoing.subList(start, end).contains(root);
                boolean nested = false;
                if (publishes) nested = PassengerMerger.sendRoot(player, root, batch);
                else connection.send(batch);
                if (publishes && valid()) {
                    published.put(player.getUUID(), new Mount(player, direct));
                    if (nested) connection.send(mount(false, direct));
                }
                if (!valid()) {
                    if (!removed) removeObserver(player, true);
                    evict(end);
                    return;
                }
                start = end;
            }
            commit();
        }

        private IntOpenHashSet liveIds() {
            IntArrayList all = new IntArrayList(ids);
            tree.collectIds(all);
            if (position) all.add(anchor.id);
            return new IntOpenHashSet(all);
        }

        /** 仅中断路径逆推未发后缀。正常路径不跟踪每个包的发送历史。 */
        void evict(int sent) {
            try {
                if (!cleanup || ids.length == 0 && sent == 0 || !sameWorld()) return;
                IntOpenHashSet live = liveIds();
                if (sent > 0) {
                    for (int i = outgoing.size() - 1; i >= sent; --i) {
                        var packet = outgoing.get(i);
                        if (packet instanceof ClientboundAddEntityPacket add) live.remove(add.getId());
                        if (packet instanceof ClientboundRemoveEntitiesPacket remove) live.addAll(remove.entityIds());
                    }
                }
                if (!live.isEmpty()) NameTagRegistry.cleanup(connection, level, live.toIntArray());
            } finally {
                close();
            }
        }

        boolean sameWorld() {
            return connection != null && connection.player.level() == level
                    && (connection.player == player || connection.player.getUUID().equals(player.getUUID()));
        }

        /** 同步发送异常时连当前分包是否生效都未知。保守清理所有可能已发的身份。 */
        void invalidate(List<Packet<? super ClientGamePacketListener>> packets) {
            if (sameWorld() && (!removed || cleanup)) {
                var live = liveIds();
                for (var packet : packets) {
                    if (packet instanceof ClientboundAddEntityPacket add) live.add(add.getId());
                    if (packet instanceof ClientboundRemoveEntitiesPacket remove) live.addAll(remove.entityIds());
                }
                if (!live.isEmpty()) NameTagRegistry.deferCleanup(connection, level, live.toIntArray());
            }
            close();
        }

        void close() {
            if (position) releaseAnchor();
            position = false;
            ids = direct = EMPTY;
            tree.close();
            releaseViews(true);
            committed.clear();
            target.clear();
        }
    }
}
