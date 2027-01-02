package com.perry.nametagapi.impl;

import com.perry.nametagapi.NameTagAPI;
import com.perry.nametagapi.api.DisplayMember;
import com.perry.nametagapi.api.DisplayPart;
import com.perry.nametagapi.api.PlayerFollow;
import com.perry.nametagapi.impl.PlayerPose.Transform;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * 固定组的成员和订阅由同槽的所有观察者共享。动态组逐观察者持有，身份仍在槽内共享。
 * 结构改变时保留旧组直到观察者提交，才能区分首发、换源与持续绑定。
 */
final class DisplayGroupState {
    private record Key(String name, EntityType<?> type) {}

    private static final class Identity {
        final int id;
        final UUID uuid = UUID.randomUUID();
        int users;

        Identity(Level level) {
            this.id = level.getNextEntityId();
            NameTagRegistry.registerFakeId(this.id);
        }
    }

    static final class Identities {
        private Map<Key, Identity> entries;

        Identity acquire(Key key, Level level) {
            if (this.entries == null) this.entries = new HashMap<>();
            Identity identity = this.entries.computeIfAbsent(key, ignored -> new Identity(level));
            identity.users++;
            return identity;
        }

        void release(Key key, Identity identity) {
            if (--identity.users == 0) {
                this.entries.remove(key);
                if (this.entries.isEmpty()) this.entries = null;
                NameTagRegistry.unregisterFakeId(identity.id);
            }
        }
    }

    private static final List<DisplayGroupState> CHANGED_GROUPS = new ArrayList<>();

    private final Identities identities;
    private final Map<String, Member> byKey = new HashMap<>();
    private final ArrayList<Member> ordered = new ArrayList<>();
    private final ArrayList<Member> dirty = new ArrayList<>();
    private int users;
    // 仅跟随组需要。数组按需复制，旧数组由各观察者持有到提交。
    private Transform[] transforms;
    private PlayerPose resolved;
    private int visibleCount;

    DisplayGroupState(Identities identities) {
        this.identities = identities;
    }

    DisplayGroupState retain() {
        this.users++;
        return this;
    }

    boolean release() {
        if (--this.users != 0) return false;
        for (Member member : this.ordered) member.close();
        return true;
    }

    private final class Member implements Runnable {
        final Key key;
        final Identity identity;
        final PlayerFollow follow;
        final int index;
        long nextWarning;
        DisplaySource source;
        DisplaySource previousSource;
        boolean queued;

        Member(DisplayPart part, Level level) {
            this.follow = part.follow();
            this.index = ordered.size();
            this.key = new Key(part.key(), part.display().getType());
            this.source = DisplaySource.of(part.display());
            this.identity = identities.acquire(this.key, level);
            this.source.subscribe(this);
        }

        @Override
        public void run() {
            if (this.queued) return;
            if (dirty.isEmpty()) CHANGED_GROUPS.add(DisplayGroupState.this);
            dirty.add(this);
            this.queued = true;
        }

        void close() {
            this.source.unsubscribe(this);
            identities.release(this.key, this.identity);
        }

        Transform transform(Transform[] frame) {
            return frame == null ? null : frame[index];
        }

        Transform resolve(PlayerPose pose, ServerPlayer host, Vec3 base, Identifier slot) {
            if (follow.mode() == PlayerFollow.Mode.NONE) return null;
            String reason = source.incompatible();
            if (reason == null) return pose.resolve(host, base, follow);
            long now = System.currentTimeMillis();
            if (now >= nextWarning) {
                nextWarning = now + 5000;
                NameTagAPI.LOGGER.warn("PlayerFollow {} on player #{} {}/{}: {}", follow.mode(),
                        host.getId(), slot, key.name(), reason);
            }
            return follow.mode() == PlayerFollow.Mode.BODY ? Transform.HIDDEN : null;
        }

        DisplayMember snapshot(float lift) {
            return new DisplayMember(this.key.name(), this.key.type(), this.identity.id, this.identity.uuid, lift);
        }
    }

    /** 在固定组构造或业务回调边界完成列表及 key 校验。 */
    void initialize(List<DisplayPart> parts, Level level) {
        this.ordered.ensureCapacity(parts.size());
        visibleCount = parts.size();
        for (DisplayPart part : parts) {
            Member member = new Member(part, level);
            if (transforms == null && part.follow().mode() != PlayerFollow.Mode.NONE) {
                transforms = new Transform[parts.size()];
            }
            this.byKey.put(part.key(), member);
            this.ordered.add(member);
        }
    }

    /** 每次重选只执行一次。同序同身份时，切换模板不会改变已提交快照。 */
    boolean reuse(List<DisplayPart> parts) {
        if (this.ordered.size() != parts.size()) return false;
        for (int i = 0; i < parts.size(); i++) {
            DisplayPart part = parts.get(i);
            Member member = this.ordered.get(i);
            if (!member.key.name().equals(part.key()) || member.key.type() != part.display().getType()
                    || !member.follow.equals(part.follow())) return false;
        }
        // 先取得所有新订阅，再释放旧订阅。两个成员交换模板时不会短暂失去最后的订阅。
        for (int i = 0; i < parts.size(); i++) {
            Member member = this.ordered.get(i);
            DisplaySource next = DisplaySource.of(parts.get(i).display());
            if (member.source == next) continue;
            next.subscribe(member);
            member.previousSource = member.source;
            member.source = next;
            member.run();
        }
        for (int i = 0; i < this.dirty.size(); i++) {
            Member member = this.dirty.get(i);
            member.previousSource.unsubscribe(member);
        }
        return true;
    }

    boolean followsPlayer() {
        return transforms != null;
    }

    Transform[] transforms() {
        return transforms;
    }

    void resolve(PlayerPose pose, ServerPlayer host, Vec3 base, Identifier slot) {
        if (resolved == pose) return;
        resolved = pose;
        Transform[] next = transforms;
        visibleCount = 0;
        for (Member member : ordered) {
            Transform value = member.resolve(pose, host, base, slot);
            if (value != Transform.HIDDEN) visibleCount++;
            if (Objects.equals(value, transforms[member.index])) continue;
            if (next == transforms) next = transforms.clone();
            next[member.index] = value;
        }
        transforms = next;
    }

    void collectRemoved(DisplayGroupState next, Transform[] old, IntArrayList removed) {
        if (next == this && old == transforms) return;
        for (Member member : this.ordered) {
            if (member.transform(old) == Transform.HIDDEN) continue;
            Member kept = next == null ? null : next.byKey.get(member.key.name());
            if (kept == null || kept.identity != member.identity || kept.transform(next.transforms) == Transform.HIDDEN) {
                removed.add(member.identity.id);
            }
        }
    }

    boolean sync(List<Packet<? super ClientGamePacketListener>> out, Vec3 at, float lift, float oldLift,
                 DisplayGroupState previous, Transform[] old) {
        var members = previous == this && lift == oldLift && old == transforms ? this.dirty : this.ordered;
        boolean spawned = false;
        for (int i = 0; i < members.size(); i++) {
            Member member = members.get(i);
            Transform pose = member.transform(transforms);
            if (pose == Transform.HIDDEN) continue;
            Member prior = previous == this ? member : previous == null ? null : previous.byKey.get(member.key.name());
            Transform before = prior == null ? null : prior.transform(old);
            DisplaySource.Change change;
            if (prior == null || prior.identity != member.identity || before == Transform.HIDDEN) {
                change = DisplaySource.Change.SPAWN;
            } else if (prior.source != member.source || prior == member && member.previousSource != null) {
                change = DisplaySource.Change.REPLACE;
            } else {
                if (!member.queued && (lift == oldLift || pose != null && pose.body()) && Objects.equals(before, pose)) continue;
                change = DisplaySource.Change.UPDATE;
            }
            spawned |= change == DisplaySource.Change.SPAWN;
            member.source.send(out, member.identity.id, member.identity.uuid, at, lift, oldLift, change, pose, before);
        }
        return spawned;
    }

    static void finishRound() {
        for (int i = 0; i < CHANGED_GROUPS.size(); i++) {
            var members = CHANGED_GROUPS.get(i).dirty;
            for (int j = 0; j < members.size(); j++) {
                Member member = members.get(j);
                member.queued = false;
                member.previousSource = null;
            }
            members.clear();
        }
        CHANGED_GROUPS.clear();
    }

    int size() {
        return visibleCount;
    }

    int entityId(String key, Transform[] frame) {
        Member member = this.byKey.get(key);
        return member == null || member.transform(frame) == Transform.HIDDEN ? -1 : member.identity.id;
    }

    int writeIds(int[] ids, int offset) {
        for (Member member : this.ordered) {
            if (member.transform(transforms) != Transform.HIDDEN) ids[offset++] = member.identity.id;
        }
        return offset;
    }

    List<DisplayMember> snapshot(float lift, Transform[] frame) {
        List<DisplayMember> result = new ArrayList<>(this.ordered.size());
        for (Member member : this.ordered) {
            if (member.transform(frame) != Transform.HIDDEN) result.add(member.snapshot(lift));
        }
        return List.copyOf(result);
    }
}
