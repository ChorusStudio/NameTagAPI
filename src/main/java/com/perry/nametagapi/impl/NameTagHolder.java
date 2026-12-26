package com.perry.nametagapi.impl;

import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.api.*;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** 每个宿主一个 holder。只有发布给出站包 hook 的乘客快照允许跨线程读取。 */
public final class NameTagHolder {
    private static final int[] EMPTY = new int[0];
    private static final int INTERVAL_CACHE_TICKS = 20;
    private static final Comparator<NameTagSlot.View> BY_PRIORITY =
            (a, b) -> Integer.compare(b.priority, a.priority);

    private final Entity observee;
    private final LinkedHashMap<Identifier, NameTagSlot> slots = new LinkedHashMap<>();
    private NameTagSlot[] orderedSlots;
    private final Map<UUID, Viewer> viewers = new LinkedHashMap<>();
    private final Set<ServerPlayer> observers = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<UUID, Mount> published = new ConcurrentHashMap<>();
    // 观察者串行同步，发包前已拷贝列表。只为整个宿主保留一块可重用的工作区。
    private final ArrayList<Packet<? super ClientGamePacketListener>> outgoing = new ArrayList<>();
    private int peakPackets;
    private int quietTicks;
    private FollowMode followMode = FollowMode.AUTO;
    private VirtualTextDisplay anchor;
    private int anchorUsers;
    private boolean suspended;
    private boolean intervalsDirty = true;
    private int intervalRefreshAt;

    /** 载具和乘客数组一起发布，切换跟随方式时不能让两边同时认领这些 id。 */
    private record Mount(ServerPlayer player, int vehicle, int[] ids, int[] direct) {}

    public NameTagHolder(Entity observee) {
        this.observee = observee;
    }

    public Entity observee() {
        return this.observee;
    }

    public boolean isEmpty() {
        return this.slots.isEmpty();
    }

    public LinkedHashMap<Identifier, NameTag> nametags() {
        LinkedHashMap<Identifier, NameTag> result = LinkedHashMap.newLinkedHashMap(this.slots.size());
        this.slots.forEach((id, slot) -> result.put(id, slot.tag));
        return result;
    }

    public Set<ServerPlayer> observers() {
        return Collections.unmodifiableSet(this.observers);
    }

    /** 只读，含坐标跟随的成员，不含锚点。 */
    public int[] visibleIds(ServerPlayer player) {
        Mount mount = this.published.get(player.getUUID());
        return mount == null || mount.player() != player ? EMPTY : mount.ids();
    }

    int[] passengersFor(ServerPlayer player, int vehicle) {
        Mount mount = this.published.get(player.getUUID());
        return mount == null || mount.player() != player || mount.vehicle() != vehicle ? EMPTY : mount.direct();
    }

    void addLine(NameTag tag, Identifier id, ServerLevel level) {
        NameTagSlot existing = this.slots.get(id);
        if (existing == null) {
            this.slots.put(id, new NameTagSlot(id, tag, level));
            this.orderedSlots = null;
        } else if (existing.tag != tag) {
            existing.replace(tag, level);
        }
    }

    void removeLine(Identifier id) {
        NameTagSlot slot = this.slots.remove(id);
        if (slot == null) return;
        this.orderedSlots = null;
        for (Viewer viewer : this.viewers.values()) {
            NameTagSlot.View view = viewer.views.remove(slot);
            if (view == null) continue;
            // 旧 API 要求 detach 立即生效。直接用上次已发的布局，不重入其它标签的回调。
            if (viewer.ranked.remove(view) && viewer.ids.length != 0) {
                var packets = new ArrayList<Packet<? super ClientGamePacketListener>>();
                viewer.commit(viewer.position, viewer.flatten(), packets);
                NameTagPackets.send(viewer.player, packets);
            }
            view.close();
        }
        slot.close();
    }

    void setFollowMode(FollowMode mode) {
        this.followMode = mode;
    }

    FollowMode followMode() {
        return this.followMode;
    }

    private VirtualTextDisplay anchor() {
        if (this.anchor == null) {
            this.anchor = new VirtualTextDisplay((ServerLevel) this.observee.level());
            NameTagRegistry.registerFakeId(this.anchor.id);
        }
        return this.anchor;
    }

    private void releaseAnchor() {
        if (--this.anchorUsers == 0) {
            NameTagRegistry.unregisterFakeId(this.anchor.id);
            this.anchor = null;
        }
    }

    void addObserver(ServerPlayer player) {
        if (this.suspended) return;
        Viewer current = this.viewers.get(player.getUUID());
        if (current != null && current.player == player) return;
        if (current != null) this.forgetPlayer(current.player);
        this.observers.add(player);
        this.viewers.put(player.getUUID(), new Viewer(player));
        this.intervalsDirty = true;
    }

    void removeObserver(ServerPlayer player) {
        Viewer viewer = this.viewerFor(player);
        if (viewer == null) return;
        viewer.evict(false);
        this.forgetPlayer(player);
    }

    private Viewer viewerFor(ServerPlayer player) {
        Viewer viewer = this.viewers.get(player.getUUID());
        return viewer != null && viewer.player == player ? viewer : null;
    }

    void syncObserversFrom(Collection<ServerPlayer> tracked) {
        for (ServerPlayer player : tracked) this.addObserver(player);
    }

    void replaceObservers(Set<ServerPlayer> tracked) {
        if (!tracked.containsAll(this.observers)) {
            for (ServerPlayer player : List.copyOf(this.observers)) {
                if (!tracked.contains(player)) this.removeObserver(player);
            }
        }
        this.syncObserversFrom(tracked);
    }

    void forgetPlayer(ServerPlayer player) {
        Viewer viewer = this.viewerFor(player);
        if (viewer == null) return;
        this.viewers.remove(player.getUUID());
        this.releaseViewer(viewer);
    }

    private void releaseViewer(Viewer viewer) {
        this.observers.remove(viewer.player);
        this.published.remove(viewer.player.getUUID());
        viewer.close();
        if (this.viewers.isEmpty()) this.releaseBuffer();
        this.intervalsDirty = true;
    }

    private void releaseBuffer() {
        this.outgoing.clear();
        this.outgoing.trimToSize();
        this.peakPackets = 0;
        this.quietTicks = 0;
    }

    public void resendPassengers(ServerPlayer player) {
        Viewer viewer = this.viewerFor(player);
        if (viewer != null && viewer.ids.length != 0) {
            viewer.tree.resend(player, viewer.mountPacket(viewer.position, viewer.direct));
        }
    }

    public void tick(int tick) {
        if (this.viewers.isEmpty()) return;
        boolean recompute = this.intervalsDirty || tick >= this.intervalRefreshAt;
        if (recompute) {
            this.intervalsDirty = false;
            this.intervalRefreshAt = tick + INTERVAL_CACHE_TICKS;
        }
        boolean position = FollowStrategy.usePosition(this.observee, this.followMode);
        Vec3 base = position ? FollowStrategy.anchorPosition(this.observee) : null;
        ClientboundBundlePacket previous = null;
        ClientboundBundlePacket alternate = null;
        int peak = 0;
        for (var iterator = this.viewers.values().iterator(); iterator.hasNext();) {
            Viewer viewer = iterator.next();
            if (!this.valid(viewer.player)) {
                // 跨世界或旧实例已移除：旧客户端世界已经失效，不能继续保留其订阅。
                iterator.remove();
                this.releaseViewer(viewer);
                continue;
            }
            try {
                viewer.sync(tick, recompute, base, false, this.outgoing);
                int size = this.outgoing.size();
                if (size == 0) continue;
                peak = Math.max(peak, size);
                if (size > 1 && size <= BundlerInfo.BUNDLE_SIZE_LIMIT && this.viewers.size() > 1) {
                    var sent = NameTagPackets.sendShared(viewer.player, this.outgoing, previous, alternate);
                    if (sent != previous) {
                        alternate = previous;
                        previous = sent;
                    }
                } else {
                    NameTagPackets.send(viewer.player, this.outgoing);
                }
            } finally {
                this.outgoing.clear();
            }
        }
        // 低负载持续一秒才回收，避免间歇动画每次都要扩容。最后一名观察者离开时立即回收。
        if (this.peakPackets > 512 && peak < this.peakPackets / 4) {
            if (++this.quietTicks >= 20) this.releaseBuffer();
        } else {
            this.quietTicks = 0;
            this.peakPackets = Math.max(peak, this.peakPackets);
        }
    }

    /** 小组跟随原版首包一起发送。大组留到 tick，避免超过原版 bundle 的上限。 */
    @SuppressWarnings("unchecked")
    public void sendInitial(ServerPlayer player, Consumer<Packet<ClientGamePacketListener>> out) {
        if (!this.valid(player)) return;
        this.addObserver(player);
        Viewer viewer = this.viewerFor(player);
        Vec3 base = FollowStrategy.usePosition(this.observee, this.followMode)
                ? FollowStrategy.anchorPosition(this.observee) : null;
        var packets = new ArrayList<Packet<? super ClientGamePacketListener>>();
        viewer.sync(0, true, base, true, packets);
        for (var packet : packets) out.accept((Packet<ClientGamePacketListener>) packet);
    }

    private boolean valid(ServerPlayer player) {
        return !this.suspended && !this.observee.isRemoved() && !player.isRemoved()
                && this.observee.level() == player.level();
    }

    private boolean canSee(NameTagSlot slot, ServerPlayer player) {
        return (NameTagConfig.SHOW_SELF_NAMETAG || this.observee != player)
                && slot.tag.isVisible(this.observee, player);
    }

    private static double height(NameTagSlot slot, ServerPlayer player) {
        return Math.max(NameTagConfig.MIN_LINE_HEIGHT, slot.tag.lineHeight(player));
    }

    /** 文本保持旧 API 的实时求值语义；组合取首个已下发的成员。 */
    public LinkedHashMap<Identifier, NameTagDisplay> displaysFor(ServerPlayer player) {
        LinkedHashMap<Identifier, NameTagDisplay> result = new LinkedHashMap<>();
        Viewer viewer = this.viewerFor(player);
        if (viewer == null || !this.valid(player)) return result;
        record Ranked(NameTagSlot slot, int priority) {}
        List<Ranked> ranked = new ArrayList<>();
        for (NameTagSlot slot : this.slots.values()) {
            if (this.canSee(slot, player)) ranked.add(new Ranked(slot, slot.tag.priority(player)));
        }
        ranked.sort(Comparator.comparingInt(Ranked::priority).reversed());
        double lift = NameTagConfig.VANILLA_NAMETAG_GAP;
        for (Ranked item : ranked) {
            NameTagSlot slot = item.slot();
            if (slot.tag instanceof DisplayTag) {
                var view = viewer.views.get(slot);
                if (view == null || view.size() == 0 || Float.isNaN(view.lift)) continue;
                result.put(slot.id, view.representative());
            } else {
                result.put(slot.id, slot.textSnapshot((float) lift));
            }
            lift += height(slot, player);
        }
        return result;
    }

    public LinkedHashMap<Identifier, List<DisplayMember>> displayGroupsFor(ServerPlayer player) {
        LinkedHashMap<Identifier, List<DisplayMember>> result = new LinkedHashMap<>();
        Viewer viewer = this.viewerFor(player);
        if (viewer == null || !this.valid(player) || viewer.ids.length == 0) return result;
        for (var view : viewer.ranked) result.put(view.slot().id, view.snapshot());
        return result;
    }

    void invalidateAll() {
        this.invalidate(null);
    }

    void invalidate(Identifier id) {
        long request = DisplaySource.nextRefresh();
        if (id == null) {
            for (NameTagSlot slot : this.slots.values()) this.invalidateSlot(slot, request);
        } else {
            NameTagSlot slot = this.slots.get(id);
            if (slot != null) this.invalidateSlot(slot, request);
        }
    }

    private void invalidateSlot(NameTagSlot slot, long request) {
        slot.invalidate(request);
        for (Viewer viewer : this.viewers.values()) {
            var view = viewer.views.get(slot);
            if (view != null) view.invalidate(request);
        }
    }

    void evictAll() {
        for (Viewer viewer : this.viewers.values()) viewer.evict(!this.observee.isRemoved());
    }

    /** 玩家在等待重生。只保留槽定义和跟随策略，不再持有观察者、网络身份和模板订阅。 */
    void suspend() {
        if (this.suspended) return;
        this.suspended = true;
        this.evictAll();
        this.releaseResources();
    }

    void releaseFakeIds() {
        this.releaseResources();
        this.slots.clear();
    }

    private void releaseResources() {
        this.orderedSlots = null;
        this.releaseBuffer();
        this.published.clear();
        for (Viewer viewer : this.viewers.values()) viewer.close();
        this.viewers.clear();
        this.observers.clear();
        for (NameTagSlot slot : this.slots.values()) slot.close();
        if (this.anchor != null) {
            NameTagRegistry.unregisterFakeId(this.anchor.id);
            this.anchor = null;
        }
        this.anchorUsers = 0;
    }

    private final class Viewer {
        final ServerPlayer player;
        final Map<NameTagSlot, NameTagSlot.View> views = new IdentityHashMap<>();
        final List<NameTagSlot.View> ranked = new ArrayList<>();
        final PassengerTree tree = new PassengerTree();
        int[] ids = EMPTY;
        int[] direct = EMPTY;
        boolean position;
        Vec3 lastPosition;

        Viewer(ServerPlayer player) {
            this.player = player;
        }

        void sync(int tick, boolean recompute, Vec3 base, boolean initial, List<Packet<? super ClientGamePacketListener>> packets) {
            this.ranked.clear();
            boolean changed = false;
            int count = 0;
            if (orderedSlots == null) orderedSlots = slots.values().toArray(NameTagSlot[]::new);
            for (NameTagSlot slot : orderedSlots) {
                if (!canSee(slot, this.player)) {
                    var hidden = this.views.remove(slot);
                    if (hidden != null) {
                        hidden.close();
                        changed = true;
                    }
                    continue;
                }
                var view = this.views.computeIfAbsent(slot, s -> s.new View());
                changed |= view.update(observee, this.player, tick, recompute);
                if (view.size() > 0) {
                    this.ranked.add(view);
                    count += view.size();
                }
            }
            // 原版 sendPairingData 不提供已有包数。给宿主和其他 mod 留出半个 bundle。
            if (initial && count > BundlerInfo.BUNDLE_SIZE_LIMIT / 4 && this.ids.length == 0) return;
            this.ranked.sort(BY_PRIORITY);
            boolean anchored = base != null && count != 0;
            if (anchored) {
                VirtualTextDisplay root = anchor();
                if (!this.position) {
                    packets.add(NameTagPackets.addAnchor(root.id, root.uuid, base));
                } else if (!base.equals(this.lastPosition)) {
                    packets.add(NameTagPackets.moveAnchor(root.id, base));
                }
            }
            this.lastPosition = base;
            double lift = NameTagConfig.VANILLA_NAMETAG_GAP;
            for (int i = 0; i < this.ranked.size(); i++) {
                var view = this.ranked.get(i);
                changed |= view.index != i;
                view.index = i;
                view.sync(packets, observee, this.player, (float) lift);
                lift += height(view.slot(), this.player);
            }
            if (changed || count != this.ids.length || anchored != this.position) {
                this.commit(anchored, changed || count != this.ids.length ? this.flatten() : this.ids, packets);
            }
        }

        int[] flatten() {
            int size = 0;
            for (var view : this.ranked) size += view.size();
            if (size == 0) return EMPTY;
            int[] next = new int[size];
            int offset = 0;
            for (var view : this.ranked) offset = view.writeIds(next, offset);
            return next;
        }

        Packet<? super ClientGamePacketListener> mountPacket(boolean anchored, int[] members) {
            if (anchored) return NameTagPackets.setPassengers(anchor.id, members);
            List<Entity> real = observee.getPassengers();
            if (real.isEmpty()) return NameTagPackets.setPassengers(observee.getId(), members);
            int[] all = new int[real.size() + members.length];
            for (int i = 0; i < real.size(); i++) all[i] = real.get(i).getId();
            System.arraycopy(members, 0, all, real.size(), members.length);
            return NameTagPackets.setPassengers(observee.getId(), all);
        }

        /** 先发布新快照，再改乘客表，最后批量删除失效成员。切换锚点无需重生组件。 */
        void commit(boolean anchored, int[] next, List<Packet<? super ClientGamePacketListener>> packets) {
            anchored &= next.length != 0;
            if (this.position == anchored && Arrays.equals(this.ids, next)) return;
            IntArrayList removed = new IntArrayList();
            if (this.ids.length > 0 && next.length == 0) {
                removed.addElements(0, this.ids);
            } else if (this.ids.length > 0 && next != this.ids) {
                IntOpenHashSet keep = new IntOpenHashSet(next);
                for (int old : this.ids) {
                    if (!keep.contains(old)) removed.add(old);
                }
                // 同一批成员只调整渲染顺序时，变换已由 sync 更新，避免整组重新骑乘。
                if (removed.isEmpty() && next.length == this.ids.length && this.position == anchored) {
                    this.ids = next;
                    published.put(this.player.getUUID(),
                            new Mount(this.player, anchored ? anchor.id : observee.getId(), next, this.direct));
                    return;
                }
            }
            int[] roots = next == this.ids ? this.direct : this.tree.rebuild(observee, next, packets, removed);
            if (next.length == 0) {
                published.remove(this.player.getUUID());
            } else {
                int vehicle = anchored ? anchor.id : observee.getId();
                published.put(this.player.getUUID(), new Mount(this.player, vehicle, next, roots));
            }
            if (this.ids.length > 0 && (anchored != this.position || next.length == 0)) {
                packets.add(this.mountPacket(this.position, EMPTY));
            }
            if (next.length != 0 && (this.position != anchored || !Arrays.equals(this.direct, roots))) {
                packets.add(this.mountPacket(anchored, roots));
            }
            if (!this.position && anchored) anchorUsers++;
            if (this.position && !anchored) {
                removed.add(anchor.id);
                releaseAnchor();
            }
            if (!removed.isEmpty()) packets.add(NameTagPackets.removeEntities(removed.toIntArray()));
            this.ids = next;
            this.direct = roots;
            this.position = anchored;
        }

        void evict(boolean resetMount) {
            if (this.ids.length == 0) return;
            published.remove(this.player.getUUID());
            IntArrayList removed = new IntArrayList(this.ids);
            this.tree.collectIds(removed);
            if (this.position) removed.add(anchor.id);
            var remove = NameTagPackets.removeEntities(removed.toIntArray());
            this.ids = EMPTY;
            if (resetMount && !this.position) {
                NameTagPackets.send(this.player, List.of(this.mountPacket(false, EMPTY), remove));
            } else {
                this.player.connection.send(remove);
            }
        }

        void close() {
            if (this.position) releaseAnchor();
            this.tree.close();
            for (var view : this.views.values()) view.close();
            this.views.clear();
            this.ranked.clear();
        }
    }
}
