package com.perry.nametagapi.impl;

import com.perry.nametagapi.api.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/** 注册顺序、布局和可见性的单位。每个观察者只保存自己已选中、已发送的内容。 */
final class NameTagSlot {
    final Identifier id;
    NameTag tag;
    private VirtualTextDisplay textDisplay;
    private int textUsers;
    private DisplayGroupState.Identities identities;
    private DisplayGroup fixedDefinition;
    private DisplayGroupState fixed;
    private long refreshRequest;

    NameTagSlot(Identifier id, NameTag tag, ServerLevel level) {
        this.id = id;
        this.replace(tag, level);
    }

    void replace(NameTag tag, ServerLevel level) {
        this.tag = tag;
        this.refreshRequest = 0;
        if (tag instanceof DisplayTag) {
            this.releaseUnusedText();
            if (this.identities == null) this.identities = new DisplayGroupState.Identities();
        } else if (this.textDisplay == null) {
            this.textDisplay = new VirtualTextDisplay(level);
            NameTagRegistry.registerFakeId(this.textDisplay.id);
        }
    }

    // 替换和下一次同步之间仍可能查询已发送的布局，或立即 detach 另一个槽。
    private void releaseUnusedText() {
        if (this.textUsers == 0 && this.textDisplay != null && this.tag instanceof DisplayTag) {
            NameTagRegistry.unregisterFakeId(this.textDisplay.id);
            this.textDisplay = null;
        }
    }

    void close() {
        if (this.textDisplay != null) NameTagRegistry.unregisterFakeId(this.textDisplay.id);
        this.textDisplay = null;
        this.identities = null;
        this.fixedDefinition = null;
        this.fixed = null;
    }

    private void release(DisplayGroupState state) {
        if (state != null && state.release() && state == this.fixed) {
            this.fixedDefinition = null;
            this.fixed = null;
        }
    }

    private DisplayGroupState fixedGroup(DisplayGroup group, Entity host) {
        if (this.fixedDefinition != group) {
            this.fixedDefinition = group;
            this.fixed = new DisplayGroupState(this.identities);
            this.fixed.initialize(group.parts(), host.level());
        }
        return this.fixed;
    }

    void invalidate(long request) {
        // 隐藏中的动态槽没有 View。记录刷新序号，等再次可见时再刷新选中的模板。
        this.refreshRequest = request;
        if (this.tag instanceof DisplayGroup group) {
            for (DisplayPart part : group.parts()) DisplaySource.of(part.display()).invalidate(request);
        }
    }

    NameTagDisplay textSnapshot(float lift) {
        return new NameTagDisplay(this.tag, this.textDisplay.id, this.textDisplay.uuid, lift);
    }

    final class View {
        private NameTag current;
        private DisplayGroupState group;
        private DisplayGroupState replacing;
        private long seen;
        private Component text;
        private boolean refresh = true;
        private int interval;
        private boolean spawned;
        private boolean textChanged;
        private byte flags;
        private byte opacity;
        private int background;
        int priority;
        int index = -1;
        float lift = Float.NaN;

        NameTagSlot slot() {
            return NameTagSlot.this;
        }

        int size() {
            return this.group == null ? 1 : this.group.size();
        }

        /** 返回 true 时才需要重新构建本观察者的乘客表。 */
        boolean update(Entity host, ServerPlayer player, int tick, boolean recomputeIntervals) {
            boolean wasFixed = this.current instanceof DisplayGroup;
            // 同一 tick 可能切换 A → B → A，期间新配对的玩家可能已建立另一份共享组。
            boolean replaced = this.current != tag || (tag instanceof DisplayGroup && this.group != fixed);
            this.current = tag;
            this.priority = tag.priority(player);
            if (replaced || recomputeIntervals) this.interval = tag.updateIntervalTicks(player);
            boolean forced = this.refresh || replaced;
            if (!forced && (this.interval <= 0 || tick % this.interval != 0)) return false;
            this.refresh = false;
            if (tag instanceof DisplayTag custom) {
                boolean switchGroup = this.group == null || wasFixed || custom instanceof DisplayGroup;
                if (switchGroup) {
                    if (this.seen != 0) this.replacing = this.group;
                    else release(this.group);
                    this.group = (custom instanceof DisplayGroup definition
                            ? fixedGroup(definition, host) : new DisplayGroupState(identities)).retain();
                    this.dropText();
                    this.text = null;
                }
                boolean changed = switchGroup;
                if (!(custom instanceof DisplayGroup)) {
                    List<DisplayPart> parts = custom.parts(host, player);
                    if (parts.isEmpty() && this.group.size() != 0) {
                        // 动态组可能长时间为空，丢弃旧成员索引和变更队列的峰值容量。
                        release(this.group);
                        this.group = new DisplayGroupState(identities).retain();
                        changed = true;
                    } else {
                        if (!(parts instanceof RandomAccess)) parts = List.copyOf(parts);
                        changed |= this.group.reconcile(parts, host.level(), refreshRequest);
                    }
                }
                if (this.group.size() == 0) {
                    release(this.replacing);
                    this.replacing = null;
                    this.seen = 0;
                }
                return changed;
            }

            boolean leaving = this.group != null;
            if (leaving) {
                this.close();
            }
            Component next = Objects.requireNonNullElse(tag.content(host, player), Component.empty());
            if (forced || !Objects.equals(this.text, next)) {
                this.text = next;
                this.textChanged = true;
            }
            return leaving || !this.spawned;
        }

        void sync(List<Packet<? super ClientGamePacketListener>> out, Entity host, ServerPlayer player, float lift) {
            boolean moved = this.lift != lift;
            this.lift = lift;
            if (this.group != null) {
                this.seen = this.group.sync(out, host.position(), lift, moved, this.seen, this.replacing);
                release(this.replacing);
                this.replacing = null;
                return;
            }

            Vec3 at = host.position();
            if (!this.spawned) {
                out.add(NameTagPackets.addDisplay(textDisplay.id, textDisplay.uuid, at));
                this.spawned = true;
                textUsers++;
            }
            byte flags = VirtualTextDisplay.styleFlags(switch (tag.seeThroughStatus(player)) {
                case ALWAYS -> true;
                case NEVER -> false;
                case VANILLA -> !host.isShiftKeyDown();
            });
            int background = VirtualTextDisplay.backgroundOrDefault(tag.backgroundColor(player));
            byte opacity = tag.textOpacity(player);
            if (this.textChanged || moved || this.flags != flags || this.background != background || this.opacity != opacity) {
                out.add(textDisplay.dataPacket(this.text, lift, flags, background, opacity));
                this.textChanged = false;
                this.flags = flags;
                this.background = background;
                this.opacity = opacity;
            }
        }

        int writeIds(int[] ids, int offset) {
            if (this.group != null) return this.group.writeIds(ids, offset);
            ids[offset] = textDisplay.id;
            return offset + 1;
        }

        NameTagDisplay representative() {
            if (this.group == null) return textSnapshot(this.lift);
            DisplayMember first = this.group.first(this.lift);
            return new NameTagDisplay(this.current, first.entityId(), first.uuid(), this.lift);
        }

        List<DisplayMember> snapshot() {
            if (this.group != null) return this.group.snapshot(this.lift);
            return List.of(new DisplayMember("main", EntityTypes.TEXT_DISPLAY, textDisplay.id, textDisplay.uuid, this.lift));
        }

        void invalidate(long request) {
            // 固定组同步字段由模板监听器更新，成员列表无需再次解析。
            this.refresh = !(tag instanceof DisplayGroup);
            if (this.group != null && this.refresh && tag instanceof DisplayTag) this.group.invalidate(request);
        }

        private void dropText() {
            if (!this.spawned) return;
            this.spawned = false;
            textUsers--;
            releaseUnusedText();
        }

        void close() {
            this.dropText();
            release(this.group);
            release(this.replacing);
            this.group = null;
            this.replacing = null;
            this.seen = 0;
        }
    }
}
