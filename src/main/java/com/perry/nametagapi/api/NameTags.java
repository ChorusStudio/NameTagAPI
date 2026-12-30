package com.perry.nametagapi.api;

import com.perry.nametagapi.impl.NameTagRegistry;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 服务端名牌入口。在宿主所属的服务端线程调用，包括查询和模板修改。
 * 每个实体上的一个 ID 对应一个槽。请使用自己模组的命名空间，结束时只摘除自己的槽。
 * 定义修改立即生效，显示在服务端 tick 末统一结算。标签回调中只可查询快照。
 */
public final class NameTags {
    private NameTags() {
    }

    /**
     * 挂载文字或 Display 组。同 ID 替换保留排列位置，重复传入同一实例不会强制刷新。
     * 建议宿主入世成功后挂载。已移除宿主的请求会被忽略。
     */
    public static void attach(Entity host, Identifier id, Tag tag) {
        NameTagRegistry.attach(host, id, tag);
    }

    /** 保留文字引用，间隔为 0。就地修改后请调用 {@link #invalidateTag}。 */
    public static void attach(Entity host, Identifier id, Component text) {
        attach(host, id, new FixedText(Objects.requireNonNull(text, "text")));
    }

    /** 使用单个模板，成员 key 为 {@code main}。无需将模板加入世界。 */
    public static void attach(Entity host, Identifier id, Display display) {
        attach(host, id, DisplayGroup.builder().part("main", display).build());
    }

    /**
     * 复制成员序列，使用模板 UUID 字符串作为 key。
     * 指定稳定 key 或多次使用同一模板时，请用 {@link DisplayGroup#builder()}。
     */
    public static void attach(Entity host, Identifier id, List<? extends Display> displays) {
        var group = DisplayGroup.builder();
        for (Display display : displays) {
            group.part(display.getUUID().toString(), display);
        }
        attach(host, id, group.build());
    }

    /** 摘除指定槽。未知 ID 无操作。之后即使用相同 ID 挂载也会建立新槽。 */
    public static void detach(Entity host, Identifier id) {
        NameTagRegistry.detach(host, id);
    }

    /** 请求重算并发送文字或重新选择动态成员。对固定组和未知 ID 无操作，不刷新模板。 */
    public static void invalidateTag(Entity host, Identifier id) {
        NameTagRegistry.invalidateTag(host, id);
    }

    /**
     * 就地修改模板的文字、物品栈或变换后，通知所有活跃绑定刷新。普通 setter 自动通知。
     * 不触发成员重选，也不刷新挂在该模板身上的槽。
     */
    public static void invalidateTemplate(Display template) {
        NameTagRegistry.invalidateTemplate(template);
    }

    /** 按挂载顺序返回当前定义的只读快照，保留 Tag 和模板引用。 */
    public static Map<Identifier, Tag> tags(Entity host) {
        return NameTagRegistry.tags(host);
    }

    /**
     * 上次完整提交的非空槽及成员的只读快照，按从下到上的布局顺序和组内顺序排列。
     * 首次提交前或追踪失效时返回空。查询不会执行标签回调。
     */
    public static Map<Identifier, List<DisplayMember>> visible(Entity host, ServerPlayer viewer) {
        return NameTagRegistry.visible(host, viewer);
    }

    /**
     * 立即向该观察者已提交的成员发送一次图腾效果。调用方负责检查当前业务权限。
     * 槽已摘除、重建或找不到有效目标时返回 false，不补播。true 仅表示发送已提交。
     * @throws IllegalStateException 在标签结算期间调用
     */
    public static boolean playTotemEffect(Entity host, ServerPlayer viewer, Identifier id, String key) {
        return NameTagRegistry.playTotemEffect(host, viewer, id, key);
    }

    private record FixedText(Component text) implements TextTag {
        @Override
        public Component content(Entity host, ServerPlayer viewer) {
            return this.text;
        }

        @Override
        public int updateIntervalTicks(ServerPlayer viewer) {
            return 0;
        }
    }
}
