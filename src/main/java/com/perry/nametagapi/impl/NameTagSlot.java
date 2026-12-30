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
        try {
            return tag.isVisible(host, player);
        } catch (Exception e) {
            warn(host, player, "isVisible", e);
            return false;
        }
    }

    /** 只有已提交的成员和 lift 可供查询。其余求值缓存只在服务端线程使用。 */
    final class View {
        private Tag current;
        private DisplayGroupState group;
        private DisplayGroupState target;
        private boolean textBound;
        private Component text;
        private int interval;
        private int intervalRefreshAt;
        private boolean textChanged;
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

        boolean prepare(Entity host, ServerPlayer player, int tick) {
            boolean replaced = current != tag;
            boolean forced = refresh || replaced;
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
                boolean due = forced || interval > 0 && tick % interval == 0;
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
                    textChanged = forced || flags != style || background != color || opacity != alpha;
                    flags = style;
                    background = color;
                    opacity = alpha;
                } else if (due && !(tag instanceof DisplayGroup)) {
                    step = "parts";
                    parts = List.copyOf(((DisplayTag) tag).parts(host, player));
                    if (parts.size() > 1) {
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
                if (value != null && (forced || !value.equals(text))) {
                    text = DisplaySource.copyText(value);
                    textChanged = true;
                }
                if (textDisplay == null) {
                    textDisplay = new VirtualTextDisplay((ServerLevel) host.level());
                    NameTagRegistry.registerFakeId(textDisplay.id);
                }
                if (!textBound) textUsers++;
                target = null;
            } else if (tag instanceof DisplayGroup definition) {
                if (fixedDefinition != definition) {
                    if (fixed == null || !fixed.reuse(definition.parts())) fixed = create(definition.parts(), host);
                    fixedDefinition = definition;
                }
                target = fixed;
            } else if (parts != null && (group == null || current instanceof DisplayGroup || !group.reuse(parts))) {
                target = create(parts, host);
            } else {
                target = group;
            }
            if (target != null && target != group) target.retain();
            current = tag;
            selected = true;
            return true;
        }

        boolean layout(Entity host, ServerPlayer player, double cursor) {
            nextLift = (float) cursor;
            if (target == null && lift != nextLift) textChanged = true;
            if (Float.isFinite(nextLift) && Float.isFinite((float) (cursor + height))) return true;
            warn(host, player, "lineHeight", new IllegalArgumentException("Non-finite cumulative lift"));
            selected = false;
            return false;
        }

        int size() {
            return target == null ? 1 : target.size();
        }

        boolean needsAppend() {
            // 原生 Display 的最终变化在所有布局完成之后才采集。
            return target != null || !textBound || textChanged;
        }

        void collectRemoved(IntArrayList removed) {
            if (group != null) group.collectRemoved(selected ? target : null, removed);
            else if (!selected || target != null) removed.add(textDisplay.id);
        }

        /** 返回本次是否生成了新身份。 */
        boolean append(List<Packet<? super ClientGamePacketListener>> out, Entity host) {
            if (target != null) return target.sync(out, host.position(), nextLift, lift, group);
            if (!textBound) out.add(NameTagPackets.addDisplay(textDisplay.id, textDisplay.uuid, host.position()));
            if (textChanged) {
                out.add(textDisplay.dataPacket(text, nextLift, flags, background, opacity));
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
            current = null;
            textBound = selected = false;
        }
    }
}
