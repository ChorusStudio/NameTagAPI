package com.perry.nametagapi.impl;

import com.perry.nametagapi.NameTagAPI;
import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.api.DisplayMember;
import com.perry.nametagapi.api.FollowMode;
import com.perry.nametagapi.api.NameTag;
import com.perry.nametagapi.api.NameTagDisplay;
import com.perry.nametagapi.mixin.ChunkMapAccessor;
import com.perry.nametagapi.mixin.EntityAccessor;
import com.perry.nametagapi.mixin.TrackedEntityAccessor;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityInLevelCallback;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** 全局状态与生命周期。 */
public final class NameTagRegistry {
    private static final Map<Integer, NameTagHolder> HOLDERS = new ConcurrentHashMap<>();

    /**
     * 我们自己造的假实体 id。
     * <p>
     * 出站包 hook 可能在非服务端线程执行，所以用并发集合：读无锁，写 O(1)。
     * 之前的「volatile + 写时复制」在批量 attach/detach 时是 O(n²)。
     * 查询频率本身很低 —— 只有原版真的发 SetPassengers 时才会被查到。
     */
    private static final Set<Integer> FAKE_IDS = ConcurrentHashMap.newKeySet();

    private NameTagRegistry() {
    }

    // ------------------------------------------------------------------ 公开 API

    /**
     * 给实体挂一条 nametag。
     * <p>
     * 必须在服务端线程调用。如果实体已经处于「已移除」状态（被 discard，<b>或者所在区块
     * 已被卸载</b> —— 两者都会走 {@code Entity#setRemoved}），这里会直接忽略并打一条
     * debug 日志，而不是抛异常：调用方此时往往还持有实体引用、以为它还活着。
     * <p>
     * {@code id} 是该实体上的槽位标识。同一个 id 再次 attach 会原地替换该槽的内容。
     */
    public static void attach(Entity observee, NameTag nametag, Identifier id) {
        Objects.requireNonNull(observee, "observee");
        Objects.requireNonNull(nametag, "nametag");
        Objects.requireNonNull(id, "id");
        ServerLevel level = serverLevel(observee);
        checkThread(level);
        if (removed(observee)) {
            // 实体已经进了移除队列（discard，或区块卸载时的 UNLOADED_TO_CHUNK）：
            // 此刻挂上去只会活到下一次 tick 清理就被整锅丢掉。忽略 + 留一条 debug 痕。
            NameTagAPI.LOGGER.debug("忽略了针对已移除/已卸载实体的 nametag attach: {} #{}",
                    observee.getType(), observee.getId());
            return;
        }
        NameTagHolder holder = getOrCreate(observee);
        boolean first = holder.isEmpty();
        holder.addLine(nametag, id, level);
        // 首次挂载可能晚于原版的配对事件。后续槽共用已有的观察者集合。
        if (first) {
            holder.syncObserversFrom(trackedPlayers(observee));
        }
    }

    public static void detach(Entity observee, Identifier id) {
        Objects.requireNonNull(observee, "observee");
        Objects.requireNonNull(id, "id");
        checkServerThread(observee);
        NameTagHolder holder = ofHolder(observee);
        if (holder == null) {
            return;
        }
        holder.removeLine(id);
        if (holder.isEmpty()) {
            holder.releaseFakeIds();
            HOLDERS.remove(registryId(observee), holder);
        }
    }

    public static void clear(Entity observee) {
        Objects.requireNonNull(observee, "observee");
        checkServerThread(observee);
        NameTagHolder holder = ofHolder(observee);
        if (holder != null) {
            release(holder);
        }
    }

    /** 强制重发该实体身上所有 nametag（用于就地修改 Component 的实现）。 */
    public static void invalidate(Entity observee) {
        Objects.requireNonNull(observee, "observee");
        checkServerThread(observee);
        NameTagHolder holder = ofHolder(observee);
        if (holder != null) {
            holder.invalidateAll();
        }
    }

    public static void invalidate(Entity observee, Identifier id) {
        Objects.requireNonNull(observee, "observee");
        Objects.requireNonNull(id, "id");
        checkServerThread(observee);
        NameTagHolder holder = ofHolder(observee);
        if (holder != null) {
            holder.invalidate(id);
        }
    }

    public static void setFollowMode(Entity observee, FollowMode mode) {
        Objects.requireNonNull(observee, "observee");
        Objects.requireNonNull(mode, "mode");
        checkServerThread(observee);
        NameTagHolder holder = ofHolder(observee);
        if (holder != null) {
            holder.setFollowMode(mode);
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
        clear(entity);
        if (entity instanceof EnderDragon dragon) {
            for (var part : dragon.getSubEntities()) clear(part);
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
        NameTagHolder previous = ofHolder(previousEntity);
        if (previous == null) {
            return;
        }
        if (previousEntity == currentEntity) {
            previous.replaceObservers(trackedPlayers(currentEntity));
            return;
        }
        var tags = previous.nametags();
        FollowMode mode = previous.followMode();
        release(previous);
        if (tags.isEmpty() || removed(currentEntity)) {
            return;
        }

        NameTagHolder target = getOrCreate(currentEntity);
        // 新实例的加载回调可能先于跨维度事件。同名槽优先保留该回调刚设置的值。
        var existing = target.nametags();
        if (existing.isEmpty()) {
            target.setFollowMode(mode);
        }
        ServerLevel level = serverLevel(currentEntity);
        tags.forEach((id, tag) -> {
            if (!existing.containsKey(id)) {
                target.addLine(tag, id, level);
            }
        });
        target.syncObserversFrom(trackedPlayers(currentEntity));
    }

    /** 当前挂着的 nametag：identifier → NameTag，按 attach 顺序（快照）。 */
    public static LinkedHashMap<Identifier, NameTag> of(Entity observee) {
        Objects.requireNonNull(observee, "observee");
        // 和 displays 一样：读的也只在服务端线程维护的内部结构
        checkServerThread(observee);
        NameTagHolder holder = ofHolder(observee);
        return holder == null ? LinkedHashMap.newLinkedHashMap(0) : holder.nametags();
    }

    public static NameTagHolder ofHolder(Entity observee) {
        NameTagHolder holder = holderFor(registryId(observee));
        // Entity.equals 只比较数字 id，旧实例不能操作重生后的新 holder。
        return holder != null && holder.observee() == observee ? holder : null;
    }

    /**
     * 某个观察者当前看到的 nametag 假实体：identifier → {@link NameTagDisplay}，
     * 按渲染顺序（自下而上，也就是 map 的遍历顺序）排列。
     * <p>
     * 详见 {@link NameTagHolder#displaysFor}：必须在服务端线程调用，且会实时求值
     * isVisible / priority / lineHeight 等用户代码。
     */
    public static LinkedHashMap<Identifier, NameTagDisplay> displays(Entity observee, ServerPlayer observer) {
        Objects.requireNonNull(observee, "observee");
        Objects.requireNonNull(observer, "observer");
        checkServerThread(observee);
        NameTagHolder holder = ofHolder(observee);
        return holder == null ? LinkedHashMap.newLinkedHashMap(0) : holder.displaysFor(observer);
    }

    public static LinkedHashMap<Identifier, List<DisplayMember>> displayGroups(Entity observee, ServerPlayer observer) {
        Objects.requireNonNull(observee, "observee");
        Objects.requireNonNull(observer, "observer");
        checkServerThread(observee);
        NameTagHolder holder = ofHolder(observee);
        return holder == null ? LinkedHashMap.newLinkedHashMap(0) : holder.displayGroupsFor(observer);
    }

    // ------------------------------------------------------------------ 供 mixin 调用

    public static void onStartTracking(Entity observee, ServerPlayer player) {
        NameTagHolder holder = ofHolder(observee);
        if (holder != null) {
            holder.addObserver(player);
        }
    }

    public static void onStopTracking(Entity observee, ServerPlayer player) {
        NameTagHolder holder = ofHolder(observee);
        if (holder != null) {
            holder.removeObserver(player);
        }
    }

    /** 在 ServerEntity#sendPairingData 的 TAIL 调用：把初始包塞进原版同一个 bundle。 */
    public static void onPairingData(Entity observee, ServerPlayer player,
                                     Consumer<Packet<ClientGamePacketListener>> out) {
        NameTagHolder holder = ofHolder(observee);
        if (holder != null) {
            holder.sendInitial(player, out);
        }
    }

    /** 出站包 hook。可能非服务端线程 —— 这里只做纯读。 */
    public static Packet<?> rewrite(ServerPlayer player, Packet<?> packet) {
        return PassengerMerger.rewrite(player, packet);
    }

    // ------------------------------------------------------------------ 周期任务

    public static void tick(MinecraftServer server) {
        int tick = server.getTickCount();
        TrackingCache tracking = null;

        for (NameTagHolder holder : HOLDERS.values()) {
            Entity observee = holder.observee();
            // 区块卸载时 PersistentEntitySectionManager#unloadEntity 会调
            // setRemoved(UNLOADED_TO_CHUNK)，而 isRemoved() 就是 removalReason != null，
            // 所以这一条同时覆盖「discard」和「区块卸载」，不会泄漏 holder。
            if (removed(observee)) {
                if (waitingForRespawn(server, observee)) {
                    holder.suspend();
                } else {
                    release(holder);
                }
                continue;
            }
            if (FollowStrategy.needsObserverSync(observee)) {
                // PlayerLookup.tracking(level, pos) 会遍历该世界的玩家。同区块的 Marker 每 tick 只查一次。
                if (tracking == null) tracking = new TrackingCache();
                holder.replaceObservers(trackedPlayers(observee, tracking));
            }
            holder.tick(tick);
        }

        if (NameTagConfig.REASSERT_INTERVAL_TICKS > 0
                && tick % NameTagConfig.REASSERT_INTERVAL_TICKS == 0) {
            for (NameTagHolder holder : HOLDERS.values()) {
                for (ServerPlayer player : holder.observers()) {
                    if (holder.visibleIds(player).length > 0) {
                        holder.resendPassengers(player);
                    }
                }
            }
        }
    }

    public static void onDisconnect(ServerPlayer player) {
        for (NameTagHolder holder : HOLDERS.values()) {
            // 断线时只释放状态，不再尝试发包。
            holder.forgetPlayer(player);
        }
        // 死亡界面和末地字幕期间退出也要清理。clear 按实例查找，旧回调不会误删新会话。
        clear(player);
    }

    public static void clearAll() {
        for (NameTagHolder holder : HOLDERS.values()) {
            holder.releaseFakeIds();
        }
        HOLDERS.clear();
        FAKE_IDS.clear();
    }

    // ------------------------------------------------------------------ 内部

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
        holder.evictAll();
        holder.releaseFakeIds();
        HOLDERS.remove(registryId(holder.observee()), holder);
    }

    private static NameTagHolder getOrCreate(Entity entity) {
        int id = registryId(entity);
        NameTagHolder previous = HOLDERS.get(id);
        if (previous != null) {
            if (previous.observee() == entity) {
                return previous;
            }
            // 其他 mod 可能在 AFTER_RESPAWN 之前就给新玩家调用 attach。只在同一会话中迁移。
            if (previous.observee() instanceof ServerPlayer oldPlayer && entity instanceof ServerPlayer newPlayer
                    && oldPlayer.connection != null && oldPlayer.connection == newPlayer.connection) {
                carryOver(oldPlayer, newPlayer);
            } else if (removed(previous.observee())) {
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

    static void registerFakeId(int id) {
        FAKE_IDS.add(id);
    }

    static void unregisterFakeId(int id) {
        FAKE_IDS.remove(id);
    }

    /**
     * 直接问原版「谁正在追踪这个实体」。
     * <p>
     * 普通实体直接使用原版追踪表。龙部件跟随本体；只有没有客户端追踪范围的实体
     * （例如 Marker）才按区块发送。追踪表暂时为空不能成为扩大可见范围的理由。
     */
    public static Set<ServerPlayer> trackedPlayers(Entity observee) {
        return trackedPlayers(observee, null);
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
        ChunkMap chunkMap = level.getChunkSource().chunkMap;
        Object tracked = ((ChunkMapAccessor) chunkMap).nametagapi$entityMap().get(observee.getId());
        if (tracked == null) {
            return Set.of();
        }
        Set<ServerPlayerConnection> seenBy = ((TrackedEntityAccessor) tracked).nametagapi$seenBy();
        if (seenBy.isEmpty()) {
            return Set.of();
        }
        Set<ServerPlayer> players = playerSet(cache, seenBy.size());
        for (ServerPlayerConnection connection : seenBy) {
            players.add(connection.getPlayer());
        }
        return players;
    }

    /** 写入口统一做线程校验；客户端实体上本来就没有 holder，直接放过。 */
    private static void checkServerThread(Entity entity) {
        if (entity.level() instanceof ServerLevel level) {
            checkThread(level);
        }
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
