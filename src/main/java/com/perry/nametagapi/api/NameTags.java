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
 * 给已入世的实体挂名牌。固定文字直接传 {@link Component}，逐玩家文字直接传 lambda。
 * <pre>{@code
 * var id = Identifier.fromNamespaceAndPath("example", "title");
 * NameTags.attach(host, id, Component.literal("商人"));
 * // 之后需要改为动态文字时，复用同一个 ID
 * NameTags.attach(host, id, (entity, viewer) -> entity.getDisplayName());
 * // 业务结束时
 * NameTags.detach(host, id);
 * }</pre>
 * 同一实体上使用相同 ID 会替换定义。请使用自己模组的命名空间，结束时只摘除自己的标签。
 * 在宿主所属的服务端线程调用，显示在 tick 末更新。可以在回调中挂载、摘除和刷新。
 * 平时立即更新定义。正在结算时，挂载、摘除和按槽刷新按调用顺序留到本轮结束后应用，
 * 不影响本轮其他观察者。回调可能逐玩家重复执行。
 */
public final class NameTags {
    private NameTags() {
    }

    /**
     * 挂载已定义的标签，适合 {@link DisplayGroup}、{@link DisplayTag} 或混合标签集合。
     * 同 ID 替换保留排列位置，重复传入同一实例不会强制刷新。
     * 建议宿主入世成功后挂载。已移除宿主的请求会被忽略。
     * @throws IllegalArgumentException 固定组在非玩家宿主上使用了玩家跟随，或定义同时实现两种标签接口
     */
    public static void attach(Entity host, Identifier id, Tag tag) {
        NameTagRegistry.attach(host, id, tag);
    }

    /**
     * 按观察者生成文字。默认每 tick 对每位可见观察者调用一次，回调不能返回 {@code null}。
     * 需要控制可见性、样式或刷新间隔时，实现 {@link TextTag}。
     */
    public static void attach(Entity host, Identifier id, TextTag text) {
        attach(host, id, (Tag) text);
    }

    /**
     * 挂载固定文字。使用相同 ID 替换时，文字、样式和布局都未变化的观察者不会收到重复更新。
     * 原地修改保留的文字对象后请调用 {@link #invalidateTag}。
     */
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
     * 不触发成员重选，也不刷新挂在该模板身上的槽。所有观察者共享模板采集时的最终值。
     */
    public static void invalidateTemplate(Display template) {
        NameTagRegistry.invalidateTemplate(template);
    }

    /** 按挂载顺序返回已应用定义的只读快照，保留 Tag 和模板引用，不含排队中的修改。 */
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
     * 在文字或单个 Display 上播放图腾效果。调用前请检查观察者的当前权限。
     * 目标尚未显示或已失效时返回 false，不补播。等价于指定成员 {@code "main"}，
     * 其他成员请用 {@link #playTotemEffect(Entity, ServerPlayer, Identifier, String)}。
     * 正在为该观察者提交此宿主的布局，或在图腾发包中递归调用时，也返回 false。
     */
    public static boolean playTotemEffect(Entity host, ServerPlayer viewer, Identifier id) {
        return playTotemEffect(host, viewer, id, "main");
    }

    /**
     * 立即向该观察者已提交的指定成员发送一次图腾效果。调用方负责检查当前业务权限。
     * 槽已摘除、重建或找不到有效目标时返回 false，不补播。true 仅表示发送已提交。
     * 正在为该观察者提交此宿主的布局，或在图腾发包中递归调用时，也返回 false。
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
