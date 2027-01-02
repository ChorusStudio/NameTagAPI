package com.perry.nametagapi.impl;

import com.perry.nametagapi.NameTagAPI;
import com.perry.nametagapi.NameTagConfig;
import com.perry.nametagapi.api.*;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;

import java.util.*;

import static com.perry.nametagapi.impl.VirtualTextDisplay.*;

/** 槽的生命周期从首次挂载到摘除。替换定义保留槽，身份仅由实际使用它的视图持有。 */
final class NameTagSlot {
    final Identifier id;
    int index = -1;
    Tag tag;
    boolean refresh;
    private VirtualTextDisplay textDisplay;
    private int textUsers;
    private DisplayGroupState.Identities identities;
    private DisplayGroup fixedDefinition;
    private DisplayGroupState fixed;
    private long nextWarning;

    NameTagSlot(Identifier id, Tag tag) {
        this.id = id;
        this.tag = tag;
    }

    static void checkHost(Entity host, Identifier id, List<DisplayPart> parts) {
        if (host instanceof ServerPlayer) return;
        for (DisplayPart part : parts) {
            if (part.follow().mode() != PlayerFollow.Mode.NONE) {
                throw new IllegalArgumentException("PlayerFollow 仅适用于玩家: " + id + "/" + part.key());
            }
        }
    }

    private void release(DisplayGroupState state) {
        if (state != null && state.release() && state == fixed) {
            fixedDefinition = null;
            fixed = null;
        }
    }

    private DisplayGroupState create(List<DisplayPart> parts, Entity host) {
        if (identities == null) identities = new DisplayGroupState.Identities();
        DisplayGroupState result = new DisplayGroupState(identities);
        result.initialize(parts, host.level());
        return result;
    }

    private void warn(Entity host, ServerPlayer player, String callback, Exception cause) {
        long now = System.currentTimeMillis();
        if (now < nextWarning) return;
        nextWarning = now + 5000;
        NameTagAPI.LOGGER.warn("Hiding tag {} on {} #{} for {} after {} failed", id, host.getType(),
                host.getId(), player.getUUID(), callback, cause);
    }

    boolean visible(Entity host, ServerPlayer player) {
        String step = "showToSelf";
        try {
            if (host == player && !tag.showToSelf()) return false;
            step = "isVisible";
            return tag.isVisible(host, player);
        } catch (Exception e) {
            warn(host, player, step, e);
            return false;
        }
    }

    record TextSnapshot(Component text, byte flags, int background, byte opacity) {}

    /** 只有已提交的成员和 lift 可供查询。其余求值缓存只在服务端线程使用。 */
    final class View {
        private Tag current;
        private DisplayGroupState group;
        private DisplayGroupState target;
        private PlayerPose.Transform[] committedPose;
        private boolean textBound;
        private Component text;
        private int interval;
        private int intervalRefreshAt;
        private int changes;
        private byte flags;
        private byte opacity;
        private int background;
        private float lift;
        float nextLift;
        double height;
        int priority;
        boolean selected;

        NameTagSlot slot() {
            return NameTagSlot.this;
        }

        boolean isCurrent() {
            return current == tag;
        }

        TextSnapshot textSnapshot() {
            return new TextSnapshot(text, flags, background, opacity);
        }

        DisplayGroupState committedGroup() {
            return group;
        }

        DisplayMember member(int index) {
            return group == null ? snapshot().getFirst() : group.member(index, lift);
        }

        boolean prepare(Entity host, ServerPlayer player, int tick) {
            boolean replaced = current != tag;
            if (tag instanceof DisplayGroup definition) {
                // 固定组在构建时已校验高度。可见性仍逐人逐轮判断，布局只在首次绑定或替换时读取。
                if (replaced) {
                    priority = definition.priority(player);
                    height = Math.max(NameTagConfig.MIN_LINE_HEIGHT, definition.lineHeight(player));
                    if (fixedDefinition != definition) {
                        if (fixed == null || !fixed.reuse(definition.parts())) fixed = create(definition.parts(), host);
                        fixedDefinition = definition;
                    }
                }
                return select(fixed);
            }
            // 替换定义需要重新求值。只有初显和显式刷新才无条件发送文字。
            boolean forceText = refresh || !textBound;
            String step = "priority";
            List<DisplayPart> parts = null;
            Component value = null;
            try {
                priority = tag.priority(player);
                step = "lineHeight";
                height = tag.lineHeight(player);
                if (!Double.isFinite(height) || height < 0) throw new IllegalArgumentException("height " + height);
                height = Math.max(NameTagConfig.MIN_LINE_HEIGHT, height);
                if (replaced || tick >= intervalRefreshAt) {
                    step = "updateIntervalTicks";
                    interval = tag.updateIntervalTicks(player);
                    if (interval < 0) throw new IllegalArgumentException("interval " + interval);
                    intervalRefreshAt = tick + 20;
                }
                boolean due = replaced || refresh || interval > 0 && tick % interval == 0;
                if (tag instanceof TextTag line) {
                    if (due) {
                        step = "content";
                        value = Objects.requireNonNull(line.content(host, player));
                    }
                    step = "seeThroughStatus";
                    byte style = VirtualTextDisplay.styleFlags(switch (line.seeThroughStatus(player)) {
                        case ALWAYS -> true;
                        case NEVER -> false;
                        case VANILLA -> !host.isShiftKeyDown();
                    });
                    step = "backgroundColor";
                    int color = VirtualTextDisplay.backgroundOrDefault(line.backgroundColor(player));
                    step = "textOpacity";
                    byte alpha = line.textOpacity(player);
                    changes = textBound ? 0 : ALL;
                    if (flags != style) changes |= FLAGS;
                    if (background != color) changes |= BACKGROUND;
                    if (opacity != alpha) changes |= OPACITY;
                    flags = style;
                    background = color;
                    opacity = alpha;
                } else if (due) {
                    step = "parts";
                    parts = ((DisplayTag) tag).parts(host, player);
                    // reuse 按下标比较。顺序访问列表先转一次，避免逐项查找。
                    if (!(parts instanceof RandomAccess)) parts = List.copyOf(parts);
                    if (group != null && !(current instanceof DisplayGroup) && group.reuse(parts)) {
                        return select(group);
                    }
                    checkHost(host, id, parts);
                    if (parts.size() == 1) {
                        Objects.requireNonNull(parts.getFirst());
                    } else if (parts.size() > 1) {
                        Set<String> keys = HashSet.newHashSet(parts.size());
                        for (DisplayPart part : parts) {
                            if (!keys.add(part.key())) throw new IllegalArgumentException("Duplicate key " + part.key());
                        }
                    }
                }
            } catch (Exception e) {
                warn(host, player, step, e);
                return false;
            }

            if (tag instanceof TextTag) {
                if (value != null && (forceText || !value.equals(text))) {
                    text = DisplaySource.copyText(value);
                    changes |= TEXT;
                }
                if (textDisplay == null) {
                    textDisplay = new VirtualTextDisplay((ServerLevel) host.level());
                    NameTagRegistry.registerFakeId(textDisplay.id);
                }
                if (!textBound) textUsers++;
                return select(null);
            }
            return select(parts == null ? group : create(parts, host));
        }

        private boolean select(DisplayGroupState next) {
            target = next;
            if (target != null && target != group) target.retain();
            current = tag;
            selected = true;
            return true;
        }

        boolean layout(Entity host, ServerPlayer player, double cursor) {
            nextLift = (float) cursor;
            if (target == null && lift != nextLift) changes |= LIFT;
            if (Float.isFinite(nextLift) && Float.isFinite((float) (cursor + height))) return true;
            warn(host, player, "lineHeight", new IllegalArgumentException("Non-finite cumulative lift"));
            selected = false;
            return false;
        }

        DisplayGroupState followGroup() {
            return target != null && target.transforms() != null ? target : null;
        }

        int size() {
            return target == null ? 1 : target.size();
        }

        boolean needsAppend() {
            return target != null || changes != 0;
        }

        void collectRemoved(IntArrayList removed) {
            if (group != null) group.collectRemoved(selected ? target : null, removed);
            else if (!selected || target != null) removed.add(textDisplay.id);
        }

        /** 返回本次是否生成了新身份。 */
        boolean append(List<Packet<? super ClientGamePacketListener>> out, Entity host) {
            if (target != null) return target.sync(out, host.position(), nextLift, lift, group, committedPose);
            if (!textBound) out.add(NameTagPackets.addDisplay(textDisplay.id, textDisplay.uuid, host.position()));
            if (changes != 0) {
                out.add(textDisplay.dataPacket(text, nextLift, flags, background, opacity, changes));
            }
            return !textBound;
        }

        int writeIds(int[] ids, int offset) {
            if (target != null) return target.writeIds(ids, offset);
            ids[offset] = textDisplay.id;
            return offset + 1;
        }

        int entityId(String key) {
            if (group != null) return group.entityId(key);
            return textBound && "main".equals(key) ? textDisplay.id : -1;
        }

        List<DisplayMember> snapshot() {
            if (group != null) return group.snapshot(lift);
            return List.of(new DisplayMember("main", EntityTypes.TEXT_DISPLAY, textDisplay.id, textDisplay.uuid, lift));
        }

        private void dropText() {
            if (--textUsers == 0) {
                NameTagRegistry.unregisterFakeId(textDisplay.id);
                textDisplay = null;
            }
            text = null;
        }

        void commit() {
            if (group != target) release(group);
            group = target;
            committedPose = group == null ? null : group.transforms();
            if (textBound && group != null) dropText();
            textBound = group == null;
            lift = nextLift;
            selected = false;
        }

        void close() {
            if (textBound || current instanceof TextTag) dropText();
            if (target != group) release(target);
            release(group);
            group = target = null;
            committedPose = null;
            current = null;
            textBound = selected = false;
        }
    }
}
