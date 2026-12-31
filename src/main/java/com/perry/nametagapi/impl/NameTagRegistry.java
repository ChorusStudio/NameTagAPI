package com.perry.nametagapi.impl;

import com.perry.nametagapi.NameTagAPI;
import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.api.*;
import com.perry.nametagapi.mixin.EntityAccessor;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Display;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.lang.ref.WeakReference;

/** 全局状态与生命周期。 */
public final class NameTagRegistry {
    private static final Map<Integer, NameTagHolder> HOLDERS = new ConcurrentHashMap<>();

    private static final Set<Integer> FAKE_IDS = ConcurrentHashMap.newKeySet();
    private static final List<NameTagHolder> ROUND = new ArrayList<>();
    private static final Deque<Cleanup> RETRY = new ArrayDeque<>();
    private enum Phase { IDLE, SETTLING, APPLYING }
    private static Phase phase = Phase.IDLE;
    private static boolean sendingEffect;

    private sealed interface Mutation {
        Entity host();
        void apply();
        Mutation redirect(Entity host);
    }

    private record Attach(Entity host, Identifier id, Tag tag) implements Mutation {
        public void apply() { attachNow(host, id, tag); }
        public Mutation redirect(Entity target) { return new Attach(target, id, tag); }
    }

    private record Detach(Entity host, Identifier id) implements Mutation {
        public void apply() { detachNow(host, id); }
        public Mutation redirect(Entity target) { return new Detach(target, id); }
    }

    private record Refresh(Entity host, Identifier id) implements Mutation {
        public void apply() { invalidateTagNow(host, id); }
        public Mutation redirect(Entity target) { return new Refresh(target, id); }
    }

    // 每次只消费交换前的一批。首次挂载查询追踪者时，其他 Mod 仍可能回调本 API。
    private static Deque<Mutation> pending = new ArrayDeque<>();
    private static Deque<Mutation> applying = new ArrayDeque<>();

    private NameTagRegistry() {}

    private static NameTagHolder find(Entity host) {
        NameTagHolder holder = HOLDERS.get(registryId(host));
        return holder != null && holder.host == host ? holder : null;
    }

    private static boolean defer() {
        return phase != Phase.IDLE || !pending.isEmpty();
    }

    private static void enqueue(Mutation mutation) {
        pending.addLast(mutation);
        // 上批重入的请求优先于后来的普通写入，普通写入仍在返回前完成。
        if (phase == Phase.IDLE) applyPending();
    }

    private static void applyPending() {
        if (pending.isEmpty()) return;
        phase = Phase.APPLYING;
        Deque<Mutation> batch = pending;
        pending = applying;
        applying = batch;
        try {
            while (!batch.isEmpty()) batch.removeFirst().apply();
        } catch (RuntimeException | Error failure) {
            batch.clear();
            pending.clear();
            throw failure;
        } finally {
            phase = Phase.IDLE;
        }
    }

    private static void redirect(Deque<Mutation> queue, Entity from, Entity to) {
        for (int n = queue.size(); n > 0; --n) {
            Mutation change = queue.removeFirst();
            if (change.host() != from) queue.addLast(change);
            else if (to != null) queue.addLast(change.redirect(to));
        }
    }

    private static void redirect(Entity from, Entity to) {
        redirect(applying, from, to);
        redirect(pending, from, to);
    }

    public static void attach(Entity host, Identifier id, Tag tag) {
        checkThread(serverLevel(host));
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(tag, "tag");
        if (tag instanceof TextTag && tag instanceof DisplayTag) {
            throw new IllegalArgumentException("Tag implements both TextTag and DisplayTag");
        }
        if (defer()) {
            if (!removed(host)) enqueue(new Attach(host, id, tag));
        } else {
            attachNow(host, id, tag);
        }
    }

    private static void attachNow(Entity host, Identifier id, Tag tag) {
        if (removed(host)) {
            NameTagAPI.LOGGER.debug("Ignoring tag {} for removed host #{}", id, host.getId());
            return;
        }
        NameTagHolder holder = getOrCreate(host);
        boolean first = holder.slots.isEmpty();
        holder.attach(id, tag);
        if (first) holder.syncObserversFrom(trackedPlayers(host));
    }

    public static void detach(Entity host, Identifier id) {
        checkThread(serverLevel(host));
        Objects.requireNonNull(id, "id");
        if (defer()) enqueue(new Detach(host, id));
        else detachNow(host, id);
    }

    private static void detachNow(Entity host, Identifier id) {
        NameTagHolder holder = find(host);
        if (holder == null) return;
        holder.detach(id);
        if (holder.disposable()) release(holder);
    }

    public static void clear(Entity host) {
        checkAdminMutation(host);
        NameTagHolder holder = find(host);
        if (holder == null) return;
        for (var id : List.copyOf(holder.slots.keySet())) holder.detach(id);
        if (holder.disposable()) release(holder);
    }

    public static void setFollowMode(Entity host, FollowMode mode) {
        checkAdminMutation(host);
        Objects.requireNonNull(mode, "mode");
        NameTagHolder holder = find(host);
        if (holder != null && !holder.slots.isEmpty()) holder.followMode = mode;
    }

    private static void checkAdminMutation(Entity host) {
        checkThread(serverLevel(host));
        if (phase != Phase.IDLE) throw new IllegalStateException("Cannot run global tag commands during settlement");
        applyPending();
    }

    public static void invalidateTag(Entity host, Identifier id) {
        checkThread(serverLevel(host));
        Objects.requireNonNull(id, "id");
        if (defer()) enqueue(new Refresh(host, id));
        else invalidateTagNow(host, id);
    }

    private static void invalidateTagNow(Entity host, Identifier id) {
        NameTagHolder holder = find(host);
        if (holder == null) return;
        NameTagSlot slot = holder.slots.get(id);
        if (slot != null && !(slot.tag instanceof DisplayGroup)) slot.refresh = true;
    }

    public static void invalidateTemplate(Display template) {
        checkThread(serverLevel(template));
        DisplaySource.invalidate(template);
    }

    public static Map<Identifier, Tag> tags(Entity host) {
        checkThread(serverLevel(host));
        NameTagHolder holder = find(host);
        return holder == null ? Map.of() : holder.tags();
    }

    public static Map<Identifier, List<DisplayMember>> visible(Entity host, ServerPlayer viewer) {
        checkThread(serverLevel(host));
        Objects.requireNonNull(viewer, "viewer");
        NameTagHolder holder = find(host);
        return holder == null ? Map.of() : holder.visible(viewer);
    }

    public static boolean playTotemEffect(Entity host, ServerPlayer viewer, Identifier id, String key) {
        checkThread(serverLevel(host));
        Objects.requireNonNull(viewer, "viewer");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(key, "key");
        if (sendingEffect) return false;
        NameTagHolder holder = find(host);
        if (holder == null) return false;
        sendingEffect = true;
        try {
            return holder.playTotemEffect(viewer, id, key);
        } finally {
            sendingEffect = false;
        }
    }

    /** 重生时玩家对象变了，但 1.21.11 的 PlayerList.respawn 会复用原 entity id。 */
    public static void carryOver(ServerPlayer oldPlayer, ServerPlayer newPlayer) {
        transfer(oldPlayer, newPlayer);
    }

    /** addDuringTeleport 忽略添加失败，Fabric 仍可能为未注册的新实例发出跨维度事件。 */
    public static void afterLevelChange(Entity previous, Entity current) {
        if (registered(current)) {
            transfer(previous, current);
        } else {
            onRejectedSpawn(current);
            // 旧实例已移除，连同龙部件一起由 tick 正常清理。
        }
    }

    private static boolean registered(Entity entity) {
        return ((EntityAccessor) entity).nametagapi$levelCallback() != EntityInLevelCallback.NULL;
    }

    public static void onRejectedSpawn(Entity entity) {
        // 不能误删重复提交的已注册实例，也不能把尚未进入可见区块的实体当作失败。
        if (entity instanceof ServerPlayer || registered(entity)) return;
        redirect(entity, null);
        release(find(entity));
        if (entity instanceof EnderDragon dragon) {
            for (var part : dragon.getSubEntities()) {
                redirect(part, null);
                release(find(part));
            }
        }
    }

    /** 普通实体跨维度会创建新实例。保留槽位和策略，在新世界重新获取观察者和虚拟实体。 */
    public static void transfer(Entity previousEntity, Entity currentEntity) {
        // 龙部件由本体构造，自己没有跨维度事件。即使本体没有标签也要迁移各部件。
        if (previousEntity instanceof EnderDragon oldDragon && currentEntity instanceof EnderDragon newDragon) {
            EnderDragonPart[] before = oldDragon.getSubEntities();
            EnderDragonPart[] after = newDragon.getSubEntities();
            for (int i = 0; i < Math.min(before.length, after.length); i++) {
                transfer(before[i], after[i]);
            }
        }
        // 即使尚未创建 Holder，也可能已有等待首次挂载的请求。
        if (previousEntity != currentEntity) redirect(previousEntity, currentEntity);
        NameTagHolder previous = find(previousEntity);
        if (previous == null) return;
        if (previousEntity == currentEntity) {
            previous.replaceObservers(trackedPlayers(currentEntity));
            return;
        }
        var tags = previous.tags();
        release(previous);
        if (tags.isEmpty() || removed(currentEntity)) return;
        NameTagHolder target = getOrCreate(currentEntity);
        if (target.slots.isEmpty()) target.followMode = previous.followMode;
        tags.forEach((id, tag) -> {
            if (!target.slots.containsKey(id)) target.attach(id, tag);
        });
        target.syncObserversFrom(trackedPlayers(currentEntity));
    }

    // seenBy 在原版发送前已经包含观察者。跟踪正在执行的配对，失败时仅保留弱引用。
    private static Pairing active;
    private static final List<FailedPair> FAILED = new ArrayList<>();

    private record FailedPair(WeakReference<Entity> host, WeakReference<ServerPlayer> player) {}

    private static final class Pairing {
        final Entity host;
        final ServerPlayer player;
        final Pairing parent = active;
        boolean sent;
        boolean cancelled;

        Pairing(Entity host, ServerPlayer player) {
            this.host = host;
            this.player = player;
        }
    }

    public static void pair(Entity host, ServerPlayer player, Vec3 positionBase, Runnable vanilla) {
        cancelPairing(host, player);
        Pairing candidate = new Pairing(host, player);
        active = candidate;
        boolean completed = false;
        try {
            vanilla.run();
            completed = candidate.sent;
        } finally {
            active = candidate.parent;
            if (!candidate.cancelled) {
                if (completed) onStartTracking(host, player, positionBase);
                else FAILED.add(new FailedPair(new WeakReference<>(host), new WeakReference<>(player)));
            }
        }
    }

    public static void pairingSent(Entity host, ServerPlayer player) {
        if (active != null && active.host == host && active.player == player) active.sent = true;
    }

    private static void cancelPairing(Entity host, ServerPlayer player) {
        for (Pairing p = active; p != null; p = p.parent) {
            if (p.host == host && p.player == player) p.cancelled = true;
        }
        if (!FAILED.isEmpty()) FAILED.removeIf(p -> p.host.get() == host && p.player.get() == player);
    }

    static boolean pairingBlocked(Entity host, ServerPlayer player) {
        if (host instanceof EnderDragonPart part) host = part.parentMob;
        for (Pairing p = active; p != null; p = p.parent) {
            if (p.host == host && p.player == player && !p.cancelled) return true;
        }
        for (int i = 0; i < FAILED.size(); i++) {
            FailedPair p = FAILED.get(i);
            if (p.host.get() == host && p.player.get() == player) return true;
        }
        return false;
    }

    public static void onStartTracking(Entity host, ServerPlayer player) {
        onStartTracking(host, player, host.trackingPosition());
    }

    private static void onStartTracking(Entity host, ServerPlayer player, Vec3 positionBase) {
        NameTagHolder holder = find(host);
        if (holder == null) return;
        holder.addObserver(player);

        // AddEntity 使用上次同步的基准。若乘客先跟到观察者未加载的旧区块，客户端会停止 tick 它。
        // 让原版 sendChanges 在 tick 末挂载前同步位置，保留所有观察者共用的相对移动基准。
        if (!(host instanceof ServerPlayer) || host.needsSync || host.isPassenger() || holder.slots.isEmpty()) return;
        int x = SectionPos.blockToSectionCoord(positionBase.x);
        int z = SectionPos.blockToSectionCoord(positionBase.z);
        ChunkPos current = host.chunkPosition();
        if (x == current.x && z == current.z) return;
        if (!FollowStrategy.usePosition(host, holder.followMode)
                && !player.level().getChunkSource().chunkMap.isChunkTracked(player, x, z)) {
            host.needsSync = true;
        }
    }

    public static void onStopTracking(Entity host, ServerPlayer player) {
        cancelPairing(host, player);
        // 部件只通过本体配对。即使本体没有标签，也要立即撤销该玩家的部件视图。
        if (host instanceof EnderDragon dragon) {
            for (var part : dragon.getSubEntities()) stopObserving(part, player);
        }
        stopObserving(host, player);
    }

    private static void stopObserving(Entity host, ServerPlayer player) {
        NameTagHolder holder = find(host);
        if (holder != null) {
            holder.removeObserver(player, true);
            if (holder.disposable()) release(holder);
        }
    }

    public static Packet<?> rewrite(ServerPlayer player, Packet<?> packet) {
        return PassengerMerger.rewrite(player, packet);
    }

    private record Cleanup(ServerGamePacketListenerImpl connection, ServerLevel level, int[] ids) {}

    static void deferCleanup(ServerGamePacketListenerImpl connection, ServerLevel level, int[] ids) {
        RETRY.addLast(new Cleanup(connection, level, ids));
    }

    static void cleanup(ServerGamePacketListenerImpl connection, ServerLevel level, int[] ids) {
        try {
            connection.send(NameTagPackets.removeEntities(ids));
        } catch (RuntimeException | Error failure) {
            deferCleanup(connection, level, ids);
            throw failure;
        }
    }

    public static void tick(MinecraftServer server) {
        tick(server, server.getTickCount());
    }

    /** 唯一结算路径。测试可以显式推进逻辑 tick，生产服使用原版 tick。 */
    public static void tick(MinecraftServer server, int tick) {
        if (!server.isSameThread() || phase != Phase.IDLE) throw new IllegalStateException("Invalid NameTag tick");
        applyPending();
        phase = Phase.SETTLING;
        try {
            settle(server, tick);
        } catch (RuntimeException | Error failure) {
            pending.clear();
            throw failure;
        } finally {
            phase = Phase.IDLE;
        }
        applyPending();
    }

    private static void settle(MinecraftServer server, int tick) {
        try {
            while (!RETRY.isEmpty()) {
                Cleanup job = RETRY.removeFirst();
                if (job.connection.player.level() == job.level) cleanup(job.connection, job.level, job.ids);
            }
            if (!FAILED.isEmpty()) FAILED.removeIf(p -> p.host.get() == null || p.player.get() == null);
            TrackingCache tracking = null;
            for (NameTagHolder holder : HOLDERS.values()) {
                Entity host = holder.host;
                if (removed(host)) {
                    if (!holder.slots.isEmpty() && waitingForRespawn(server, host)) holder.suspend(true);
                    else release(holder);
                    continue;
                }
                if (FollowStrategy.needsObserverSync(host)) {
                    if (tracking == null) tracking = new TrackingCache();
                    holder.replaceObservers(trackedPlayers(host, tracking));
                }
                ROUND.add(holder);
                holder.collect();
            }
            for (int i = 0; i < ROUND.size(); i++) ROUND.get(i).prepare(tick);
            DisplaySource.captureAll();
            int interval = NameTagConfig.REASSERT_INTERVAL_TICKS;
            boolean reassert = interval > 0 && tick % interval == 0;
            for (int i = 0; i < ROUND.size(); i++) {
                NameTagHolder holder = ROUND.get(i);
                holder.dispatch(reassert);
                if (holder.disposable()) release(holder);
            }
        } catch (RuntimeException | Error cause) {
            // 已采集的差分不能跨轮重放。继续运行前先撤销所有提交，再清场并从完整基线重建。
            for (NameTagHolder holder : HOLDERS.values()) holder.invalidateAll();
            throw cause;
        } finally {
            for (int i = 0; i < ROUND.size(); i++) ROUND.get(i).finish();
            ROUND.clear();
            DisplaySource.finishRound();
        }
    }

    public static void onDisconnect(ServerPlayer player) {
        redirect(player, null);
        for (Pairing p = active; p != null; p = p.parent) if (p.player == player) p.cancelled = true;
        FAILED.removeIf(p -> p.player.get() == player);
        RETRY.removeIf(job -> job.connection.player == player);
        for (NameTagHolder holder : HOLDERS.values()) {
            holder.removeObserver(player, false);
            if (holder.disposable()) release(holder);
        }
        release(find(player));
    }

    public static void clearAll() {
        pending.clear();
        applying.clear();
        for (NameTagHolder holder : HOLDERS.values()) holder.suspend(false);
        HOLDERS.clear();
        FAKE_IDS.clear();
        FAILED.clear();
        RETRY.clear();
        DisplaySource.clear();
    }

    private static boolean removed(Entity entity) {
        return entity.isRemoved() || entity instanceof EnderDragonPart part && part.parentMob.isRemoved();
    }

    /**
     * 玩家死亡 20 tick 后会被移出世界，第一次进入末地返回传送门时也会先移除再播放字幕。
     * 两种情况下都要等客户端请求重生，当前会话仍由 PlayerList 持有。
     */
    private static boolean waitingForRespawn(MinecraftServer server, Entity entity) {
        if (!(entity instanceof ServerPlayer player)) return false;
        Entity.RemovalReason reason = player.getRemovalReason();
        return (reason == Entity.RemovalReason.KILLED
                || (reason == Entity.RemovalReason.CHANGED_DIMENSION && player.wonGame))
                && server.getPlayerList().getPlayer(player.getUUID()) == player;
    }

    private static int registryId(Entity entity) {
        // PlayerList.respawn 先共享连接并执行 restoreFrom（包含 Fabric COPY_FROM 回调），
        // 再把旧 id 分给新玩家。回调里 attach 不能把构造器分配的临时 id 留在表里。
        if (entity instanceof ServerPlayer player && player.connection != null && !player.isRemoved()) {
            ServerPlayer original = player.connection.player;
            if (original != null && original != player && original.isRemoved()
                    && original.getUUID().equals(player.getUUID())) {
                return original.getId();
            }
        }
        return entity.getId();
    }

    private static void release(NameTagHolder holder) {
        if (holder == null) return;
        holder.suspend(true);
        HOLDERS.remove(registryId(holder.host), holder);
    }

    private static NameTagHolder getOrCreate(Entity entity) {
        int id = registryId(entity);
        NameTagHolder previous = HOLDERS.get(id);
        if (previous != null) {
            if (previous.host == entity) {
                return previous;
            }
            // 其他 mod 可能在 AFTER_RESPAWN 之前就给新玩家调用 attach。只在同一会话中迁移。
            if (previous.host instanceof ServerPlayer oldPlayer && entity instanceof ServerPlayer newPlayer
                    && oldPlayer.connection != null && oldPlayer.connection == newPlayer.connection) {
                carryOver(oldPlayer, newPlayer);
            } else if (removed(previous.host)) {
                release(previous);
            } else {
                throw new IllegalStateException("不同的活动实体使用了同一 entity id: " + id);
            }
        }
        return HOLDERS.computeIfAbsent(id, ignored -> new NameTagHolder(entity));
    }

    static NameTagHolder holderFor(int entityId) {
        return HOLDERS.get(entityId);
    }

    static boolean isFakeId(int id) {
        return FAKE_IDS.contains(id);
    }

    // 1.21.11 的 Entity 构造器从全局计数器分配 ID，所有虚拟实体也共用这一序列。
    static int nextEntityId() {
        return EntityAccessor.nametagapi$entityCounter().incrementAndGet();
    }

    static void registerFakeId(int id) {
        FAKE_IDS.add(id);
    }

    static void unregisterFakeId(int id) {
        FAKE_IDS.remove(id);
    }

    /**
     * 通过 Fabric 查询实体的追踪者。龙部件跟随本体，只有追踪范围为零的实体
     * （例如 Marker）才按区块查询。普通实体没有追踪者时不能扩大可见范围。
     */
    public static Set<ServerPlayer> trackedPlayers(Entity observee) {
        return trackedPlayers(observee, null);
    }

    /** 只复核特殊宿主的已有视图。龙部件由本体的解除配对事件回收。 */
    static boolean stillTrackingSpecialHost(Entity host, ServerPlayer player) {
        if (host instanceof EnderDragonPart part) {
            return !part.parentMob.isRemoved() && !pairingBlocked(part.parentMob, player);
        }
        ServerLevel level = player.level();
        ChunkPos pos = host.chunkPosition();
        return level.getEntity(host.getId()) == host
                && level.getChunkSource().chunkMap.isChunkTracked(player, pos.x, pos.z)
                && !pairingBlocked(host, player) && host.broadcastToPlayer(player);
    }

    private record TrackedChunk(ServerLevel level, ChunkPos pos) {}

    // replaceObservers 会立即消费集合，不会保存引用。一个 tick 内复用筛选工作区，
    // 仍逐宿主调用 broadcastToPlayer，不把某个 Marker 的可见性套给同区块的其它宿主。
    private static final class TrackingCache {
        final Map<TrackedChunk, Collection<ServerPlayer>> chunks = new HashMap<>();
        final Set<ServerPlayer> players = Collections.newSetFromMap(new IdentityHashMap<>());
    }

    private static Set<ServerPlayer> playerSet(TrackingCache cache, int size) {
        if (cache == null) return Collections.newSetFromMap(new IdentityHashMap<>(size));
        cache.players.clear();
        return cache.players;
    }

    private static Set<ServerPlayer> trackedPlayers(Entity observee, TrackingCache cache) {
        if (!(observee.level() instanceof ServerLevel level) || removed(observee)) {
            return Set.of();
        }
        if (observee instanceof EnderDragonPart part) {
            return trackedPlayers(part.parentMob, cache);
        }
        if (observee.getType().clientTrackingRange() == 0) {
            if (level.getEntity(observee.getId()) != observee) {
                return Set.of();
            }
            Collection<ServerPlayer> tracking = cache == null
                    ? PlayerLookup.tracking(level, observee.chunkPosition())
                    : cache.chunks.computeIfAbsent(new TrackedChunk(level, observee.chunkPosition()),
                            chunk -> PlayerLookup.tracking(chunk.level(), chunk.pos()));
            if (tracking.isEmpty()) {
                return Set.of();
            }
            Set<ServerPlayer> players = playerSet(cache, tracking.size());
            for (ServerPlayer player : tracking) {
                if (observee.broadcastToPlayer(player)) {
                    players.add(player);
                }
            }
            return players;
        }
        // Fabric 只承诺返回 Collection。保留原有 Set 签名，已有集合无需再次复制。
        Collection<ServerPlayer> tracking = PlayerLookup.tracking(observee);
        return tracking instanceof Set<ServerPlayer> players ? players : Set.copyOf(tracking);
    }

    private static ServerLevel serverLevel(Entity entity) {
        if (!(entity.level() instanceof ServerLevel level)) {
            throw new IllegalArgumentException("NameTagAPI 只能在服务端使用");
        }
        return level;
    }

    private static void checkThread(ServerLevel level) {
        MinecraftServer server = level.getServer();
        if (!server.isSameThread()) {
            throw new IllegalStateException("NameTagAPI 必须在服务端线程调用");
        }
    }
}
