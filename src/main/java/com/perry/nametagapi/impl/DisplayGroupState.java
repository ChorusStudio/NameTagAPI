package com.perry.nametagapi.impl;

import com.perry.nametagapi.api.DisplayMember;
import com.perry.nametagapi.api.DisplayPart;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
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
        DisplaySource source;
        DisplaySource previousSource;
        boolean queued;

        Member(DisplayPart part, Level level) {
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

        DisplaySource.Change change(DisplayGroupState previous) {
            if (previous == DisplayGroupState.this) {
                return this.previousSource == null ? DisplaySource.Change.UPDATE : DisplaySource.Change.REPLACE;
            }
            Member old = previous == null ? null : previous.byKey.get(this.key.name());
            if (old == null || this.identity != old.identity) return DisplaySource.Change.SPAWN;
            return this.source == old.source ? DisplaySource.Change.UPDATE : DisplaySource.Change.REPLACE;
        }

        DisplayMember snapshot(float lift) {
            return new DisplayMember(this.key.name(), this.key.type(), this.identity.id, this.identity.uuid, lift);
        }
    }

    /** 在固定组构造或业务回调边界完成列表及 key 校验。 */
    void initialize(List<DisplayPart> parts, Level level) {
        this.ordered.ensureCapacity(parts.size());
        for (DisplayPart part : parts) {
            Member member = new Member(part, level);
            this.byKey.put(part.key(), member);
            this.ordered.add(member);
        }
    }

    /** 每次重选只执行一次。同序同身份时，切换模板不会改变已提交快照。 */
    boolean reuse(List<DisplayPart> parts) {
        if (this.ordered.size() != parts.size()) return false;
        for (int i = 0; i < parts.size(); i++) {
            DisplayPart part = parts.get(i);
            Key key = this.ordered.get(i).key;
            if (!key.name().equals(part.key()) || key.type() != part.display().getType()) return false;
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

    void collectRemoved(DisplayGroupState next, IntArrayList removed) {
        if (next == this) return;
        for (Member member : this.ordered) {
            Member kept = next == null ? null : next.byKey.get(member.key.name());
            if (kept == null || kept.identity != member.identity) removed.add(member.identity.id);
        }
    }

    boolean sync(List<Packet<? super ClientGamePacketListener>> out, Vec3 at, float lift, float oldLift,
                 DisplayGroupState previous) {
        var members = previous == this && lift == oldLift ? this.dirty : this.ordered;
        boolean spawned = false;
        for (int i = 0; i < members.size(); i++) {
            Member member = members.get(i);
            var change = member.change(previous);
            spawned |= change == DisplaySource.Change.SPAWN;
            member.source.send(out, member.identity.id, member.identity.uuid, at, lift, oldLift, change);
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
        return this.ordered.size();
    }

    int entityId(String key) {
        Member member = this.byKey.get(key);
        return member == null ? -1 : member.identity.id;
    }

    int writeIds(int[] ids, int offset) {
        for (Member member : this.ordered) ids[offset++] = member.identity.id;
        return offset;
    }

    List<DisplayMember> snapshot(float lift) {
        List<DisplayMember> result = new ArrayList<>(this.ordered.size());
        for (Member member : this.ordered) result.add(member.snapshot(lift));
        return List.copyOf(result);
    }
}
