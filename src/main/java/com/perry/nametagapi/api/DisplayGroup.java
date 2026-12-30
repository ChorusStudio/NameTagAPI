package com.perry.nametagapi.api;

import com.perry.nametagapi.NameTagConfig;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * 所有可见观察者共用一份成员列表，调用方仍可修改每个 Display 的同步字段。
 * 用 {@link Builder#visibleWhen} 控制整组的可见性。
 */
public final class DisplayGroup implements DisplayTag {
    private final List<DisplayPart> parts;
    private final BiPredicate<Entity, ServerPlayer> visibility;
    private final boolean showToSelf;
    private final double height;
    private final int priority;

    private DisplayGroup(Builder builder) {
        this.parts = List.copyOf(builder.parts);
        this.visibility = builder.visibility;
        this.showToSelf = builder.showToSelf;
        this.height = builder.height;
        this.priority = builder.priority;
        if (!Double.isFinite(this.height) || this.height < 0) {
            throw new IllegalArgumentException("Display 组高度必须为非负有限数");
        }
        Set<String> keys = HashSet.newHashSet(this.parts.size());
        for (DisplayPart part : this.parts) {
            if (!keys.add(part.key())) {
                throw new IllegalArgumentException("重复的 Display 成员 key: " + part.key());
            }
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 按构建顺序返回只读列表。列表只包含成员，不携带可见性或布局设置。 */
    public List<DisplayPart> parts() {
        return this.parts;
    }

    @Override
    public List<DisplayPart> parts(Entity host, ServerPlayer viewer) {
        return this.parts;
    }

    @Override
    public boolean showToSelf() {
        return this.showToSelf;
    }

    @Override
    public boolean isVisible(Entity host, ServerPlayer viewer) {
        return this.visibility.test(host, viewer);
    }

    @Override
    public double lineHeight(ServerPlayer viewer) {
        return this.height;
    }

    @Override
    public int priority(ServerPlayer viewer) {
        return this.priority;
    }

    @Override
    public int updateIntervalTicks(ServerPlayer viewer) {
        return 0;
    }

    public static final class Builder {
        private final List<DisplayPart> parts = new ArrayList<>();
        private BiPredicate<Entity, ServerPlayer> visibility = (host, viewer) -> true;
        private boolean showToSelf;
        private double height = NameTagConfig.DEFAULT_LINE_HEIGHT;
        private int priority;

        private Builder() {
        }

        public Builder part(String key, Display display) {
            this.parts.add(new DisplayPart(key, display));
            return this;
        }

        /** 允许玩家看到自己的这一组。仍受 {@link #visibleWhen} 限制。 */
        public Builder showToSelf() {
            this.showToSelf = true;
            return this;
        }

        /** 设置每轮检查的接收条件，默认对所有有效观察者显示。 */
        public Builder visibleWhen(BiPredicate<Entity, ServerPlayer> predicate) {
            this.visibility = Objects.requireNonNull(predicate, "predicate");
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
            return new DisplayGroup(this);
        }
    }
}
