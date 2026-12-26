package com.perry.nametagapi.api;

import com.perry.nametagapi.NameTagConfig;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 成员列表和槽布局固定，Display 本身仍由调用方维护。
 * 同步字段的变更会自动发送。直接修改嵌套对象，绕过了同步字段的更新通知时，
 * 可调用 {@link NameTags#invalidate(Entity, Identifier)} 强制刷新该槽。
 */
public record DisplayGroup(List<DisplayPart> parts, double height, int priority) implements DisplayTag {
    public DisplayGroup {
        parts = List.copyOf(parts);
        if (!Double.isFinite(height) || height < 0) {
            throw new IllegalArgumentException("Display 组高度必须为非负有限数");
        }
        Set<String> keys = HashSet.newHashSet(parts.size());
        for (DisplayPart part : parts) {
            if (!keys.add(part.key())) {
                throw new IllegalArgumentException("重复的 Display 成员 key: " + part.key());
            }
        }
    }

    @Override
    public List<DisplayPart> parts(Entity observee, ServerPlayer observer) {
        return this.parts;
    }

    @Override
    public double lineHeight(ServerPlayer observer) {
        return this.height;
    }

    @Override
    public int priority(ServerPlayer observer) {
        return this.priority;
    }

    @Override
    public int updateIntervalTicks(ServerPlayer observer) {
        return 0;
    }

    public static final class Builder {
        private final List<DisplayPart> parts = new ArrayList<>();
        private double height = NameTagConfig.DEFAULT_LINE_HEIGHT;
        private int priority;

        Builder() {
        }

        public Builder part(String key, Display display) {
            this.parts.add(new DisplayPart(key, display));
            return this;
        }

        /** 为上方的下一槽留出的高度，单位为格。 */
        public Builder height(double height) {
            this.height = height;
            return this;
        }

        public Builder priority(int priority) {
            this.priority = priority;
            return this;
        }

        public DisplayGroup build() {
            return new DisplayGroup(this.parts, this.height, this.priority);
        }
    }
}
