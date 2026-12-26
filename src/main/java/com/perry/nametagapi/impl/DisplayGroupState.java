package com.perry.nametagapi.impl;

import com.perry.nametagapi.api.DisplayMember;
import com.perry.nametagapi.api.DisplayPart;
import com.perry.nametagapi.mixin.EntityAccessor;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * 固定组每槽只建一份成员表和订阅。观察者只记录上次消费的批次与自己的抬升量。
 * 动态 DisplayTag 的成员可以因人而异，每个观察者单独维护一份，只有网络身份共享。
 */
final class DisplayGroupState {
    private record Key(String name, EntityType<?> type) {}

    private static final class Identity {
        final int id;
        final UUID uuid = UUID.randomUUID();
        int users;

        Identity(Level level) {
            this.id = EntityAccessor.entityCounter().incrementAndGet();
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

    private final Identities identities;
    private final Map<String, Member> byKey = new HashMap<>();
    private final ArrayList<Member> ordered = new ArrayList<>();
    private ArrayList<Member> dirty = new ArrayList<>();
    private ArrayList<Member> latest = new ArrayList<>();
    private long version;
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
        Display display;
        DisplaySource source;
        int queuedAt = -1;
        long revision = DisplaySource.NEW_ENTITY;
        short rotation;
        long changedIn;
        long previousChange;
        long beforeRevision;
        short beforeRotation;

        Member(DisplayPart part, Level level, long refreshRequest) {
            this.key = new Key(part.key(), part.display().getType());
            this.identity = identities.acquire(this.key, level);
            this.bind(part.display(), refreshRequest);
        }

        void bind(Display next, long refreshRequest) {
            if (this.display == next) return;
            if (this.source != null) this.source.unsubscribe(this);
            this.display = next;
            this.source = DisplaySource.of(next);
            // 选中模板时补上隐藏或空组期间的刷新，不在每次求值时遍历所有模板。
            if (refreshRequest != 0) this.source.invalidate(refreshRequest);
            this.source.subscribe(this);
            if (this.revision != DisplaySource.NEW_ENTITY) this.revision = DisplaySource.REPLACED_SOURCE;
            this.run();
        }

        @Override
        public void run() {
            if (this.queuedAt == -1) {
                this.queuedAt = dirty.size();
                dirty.add(this);
            }
        }

        void close() {
            if (this.queuedAt >= 0) {
                Member last = dirty.removeLast();
                if (last != this) {
                    last.queuedAt = this.queuedAt;
                    dirty.set(this.queuedAt, last);
                }
            }
            this.source.unsubscribe(this);
            identities.release(this.key, this.identity);
        }

        void capture() {
            this.queuedAt = -1;
            this.previousChange = this.changedIn;
            this.changedIn = version;
            this.beforeRevision = this.revision;
            this.beforeRotation = this.rotation;
            this.revision = this.source.revision();
            this.rotation = (short) ((Mth.packDegrees(this.display.getYRot()) << 8)
                    | (Mth.packDegrees(this.display.getXRot()) & 255));
        }

        void send(List<Packet<? super ClientGamePacketListener>> out, Vec3 at, float lift, boolean moved,
                  long previous, int oldRotation) {
            if (previous == DisplaySource.NEW_ENTITY) {
                out.add(NameTagPackets.addDisplay(this.identity.id, this.identity.uuid, this.key.type(), at,
                        this.display.getYRot(), this.display.getXRot()));
            } else if (oldRotation != this.rotation) {
                out.add(new ClientboundMoveEntityPacket.Rot(this.identity.id,
                        (byte) (this.rotation >> 8), (byte) this.rotation, false));
            }
            var packet = this.source.packet(this.identity.id, lift, previous, moved);
            if (packet != null) out.add(packet);
        }

        DisplayMember snapshot(float lift) {
            return new DisplayMember(this.key.name(), this.key.type(), this.identity.id, this.identity.uuid, lift);
        }
    }

    /** 只有动态组会原地改动。固定组在构造时已验证过成员 key。 */
    void initialize(List<DisplayPart> parts, Level level) {
        this.ordered.ensureCapacity(parts.size());
        for (DisplayPart part : parts) {
            Member member = new Member(part, level, 0);
            this.byKey.put(part.key(), member);
            this.ordered.add(member);
        }
    }

    boolean reconcile(List<DisplayPart> parts, Level level, long refreshRequest) {
        boolean same = parts.size() == this.ordered.size();
        for (int i = 0; same && i < parts.size(); i++) {
            DisplayPart part = parts.get(i);
            Key key = this.ordered.get(i).key;
            same = key.name().equals(part.key()) && key.type() == part.display().getType();
        }
        if (same) {
            for (int i = 0; i < parts.size(); i++) this.ordered.get(i).bind(parts.get(i).display(), refreshRequest);
            return false;
        }
        Set<String> keys = HashSet.newHashSet(parts.size());
        for (DisplayPart part : parts) {
            if (!keys.add(part.key())) throw new IllegalArgumentException("重复的 Display key: " + part.key());
        }
        this.latest.clear();
        this.ordered.clear();
        for (DisplayPart part : parts) {
            Member member = this.byKey.get(part.key());
            if (member == null || member.key.type() != part.display().getType()) {
                if (member != null) member.close();
                member = new Member(part, level, refreshRequest);
                this.byKey.put(part.key(), member);
            } else {
                member.bind(part.display(), refreshRequest);
            }
            this.ordered.add(member);
        }
        this.byKey.entrySet().removeIf(entry -> {
            if (keys.contains(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        return true;
    }

    int size() {
        return this.ordered.size();
    }

    int writeIds(int[] ids, int offset) {
        for (Member member : this.ordered) ids[offset++] = member.identity.id;
        return offset;
    }

    /** 只保留最近一次差分。首次配对可在两次 tick 之间发生，不能消费掉老观察者的变更。 */
    long sync(List<Packet<? super ClientGamePacketListener>> out, Vec3 at, float lift, boolean moved,
              long seen, DisplayGroupState replacing) {
        if (!this.dirty.isEmpty()) {
            this.version++;
            this.latest.clear();
            var spare = this.latest;
            this.latest = this.dirty;
            this.dirty = spare;
            for (int i = 0; i < this.latest.size(); i++) this.latest.get(i).capture();
        }
        if (replacing != null) {
            // 同 key 同类型复用实体。换源必须显式发送默认字段，避免客户端残留旧样式。
            for (Member member : this.ordered) {
                Member old = replacing.byKey.get(member.key.name());
                if (old == null || old.identity != member.identity) {
                    member.send(out, at, lift, moved, DisplaySource.NEW_ENTITY, 0);
                } else if (old.previousChange > seen) {
                    member.send(out, at, lift, moved, DisplaySource.REPLACED_SOURCE, Integer.MIN_VALUE);
                } else {
                    // 新玩家可能已配对并推进了旧组。按该成员最后一次实际下发的值做差分。
                    boolean behind = old.changedIn > seen;
                    long revision = behind ? old.beforeRevision : old.revision;
                    member.send(out, at, lift, moved, old.source == member.source ? revision : DisplaySource.REPLACED_SOURCE,
                            behind ? old.beforeRotation : old.rotation);
                }
            }
        } else if (seen == 0) {
            for (Member member : this.ordered) member.send(out, at, lift, moved, DisplaySource.NEW_ENTITY, 0);
        } else if (moved || seen != this.version) {
            // 新观察者可在两次 tick 之间推进多个批次。只补发落后的成员，避免重启无关插值。
            List<Member> changed = moved || seen < this.version - 1 ? this.ordered : this.latest;
            for (int i = 0; i < changed.size(); i++) {
                Member member = changed.get(i);
                boolean delta = member.changedIn > seen;
                if (!delta && !moved) continue;
                if (member.previousChange > seen) {
                    member.send(out, at, lift, moved, DisplaySource.REPLACED_SOURCE, Integer.MIN_VALUE);
                    continue;
                }
                member.send(out, at, lift, moved, delta ? member.beforeRevision : member.revision,
                        delta ? member.beforeRotation : member.rotation);
            }
        }
        return this.version;
    }

    void invalidate(long request) {
        for (Member member : this.ordered) member.source.invalidate(request);
    }

    DisplayMember first(float lift) {
        return this.ordered.getFirst().snapshot(lift);
    }

    List<DisplayMember> snapshot(float lift) {
        List<DisplayMember> result = new ArrayList<>(this.ordered.size());
        for (Member member : this.ordered) result.add(member.snapshot(lift));
        return List.copyOf(result);
    }
}
