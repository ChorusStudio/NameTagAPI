package com.perry.nametagapi.api;

import com.perry.nametagapi.impl.NameTagHolder;
import com.perry.nametagapi.impl.NameTagRegistry;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;

import java.util.LinkedHashMap;
import java.util.List;

/**
 * 唯一入口。
 * <p>
 * <b>纯服务端 mod</b>：所有方法都必须在服务端线程调用，没有任何客户端 API —— 假实体的
 * 渲染完全由原版客户端依据我们下发的包自己完成。
 */
public final class NameTags {
    private NameTags() {
    }

    /**
     * 给实体挂一条 nametag。不会立刻发包，由 tick 统一差分下发。
     * <p>
     * {@code id} 是这条 nametag 在<b>该实体</b>身上的标识：{@link #detach} 靠它摘除。
     * 同一个实体上重复 attach 同一个 id 表示<b>原地替换</b>。文本行保留原有的假实体身份，
     * {@link DisplayTag} 通过成员 key 和类型匹配。传同一个标签实例不会触发刷新，
     * 就地修改内容后可调用 {@link #invalidate(Entity, Identifier)}。建议以自己的 mod id 起头：
     * {@code Identifier.fromNamespaceAndPath(MyMod.MOD_ID, "mana_bar")}。
     * <p>
     * 实体被移除或区块卸载时清理标签，对已移除实体的挂载请求会被忽略。
     * 玩家重生和实体跨维度时迁移标签及槽 ID，玩家重新连接后需要重新挂载。
     */
    public static void attach(Entity observee, NameTag nametag, Identifier id) {
        NameTagRegistry.attach(observee, nametag, id);
    }

    /**
     * 用调用方维护的 Display 作为模板，成员 key 为 {@code main}。
     * 无需把模板加入世界，已在世界中的模板仍按原版规则独立存在。
     * 同步字段的变更会自动发送。直接修改嵌套对象时可用 {@link #invalidate(Entity, Identifier)}。
     */
    public static void attach(Entity observee, Display display, Identifier id) {
        attach(observee, DisplayTag.builder().part("main", display).build(), id);
    }

    /**
     * 把整组 Display 挂进同一个槽。成员列表在此处复制，使用源实体 UUID 字符串作为稳定 key。
     * 要指定 key、整组高度或优先级，可用 {@link DisplayTag#builder()}。
     */
    public static void attach(Entity observee, List<? extends Display> displays, Identifier id) {
        DisplayGroup.Builder builder = DisplayTag.builder();
        for (Display display : displays) {
            builder.part(display.getUUID().toString(), display);
        }
        attach(observee, builder.build(), id);
    }

    /** 设置该宿主全部槽的跟随方式，请在挂载标签后调用。 */
    public static void setFollowMode(Entity observee, FollowMode mode) {
        NameTagRegistry.setFollowMode(observee, mode);
    }

    /** 摘掉该实体上 identifier 对应的那一条；该 id 没挂着时什么都不做。 */
    public static void detach(Entity observee, Identifier id) {
        NameTagRegistry.detach(observee, id);
    }

    /** 摘掉全部。 */
    public static void clear(Entity observee) {
        NameTagRegistry.clear(observee);
    }

    /** 通知 API 刷新该实体的所有槽，例如就地修改了 MutableComponent 或 Display。 */
    public static void invalidate(Entity observee) {
        NameTagRegistry.invalidate(observee);
    }

    /** 刷新指定槽。共享同一模板的其它槽也会收到其变更。优先使用 Display 的 setter。 */
    public static void invalidate(Entity observee, Identifier id) {
        NameTagRegistry.invalidate(observee, id);
    }

    /**
     * 当前挂着的 nametag 快照：identifier → NameTag，按 attach 顺序。
     * <p>
     * 返回的是拷贝，遍历时对该实体 attach / detach 都是安全的。
     * <p>
     * 必须在服务端线程调用。
     */
    public static LinkedHashMap<Identifier, NameTag> of(Entity observee) {
        return NameTagRegistry.of(observee);
    }

    /**
     * 某个观察者当前能看到的 nametag 假实体：identifier → {@link NameTagDisplay}，
     * 按渲染顺序（<b>自下而上</b>，也就是 map 的遍历顺序）排列。
     * <p>
     * 被观察者身上没挂 nametag、或该玩家根本没在观察它时返回空 map。
     * <p>
     * 旧文本行实时求值。Display 组只返回上次同步的首个成员。
     *
     * @deprecated 请用 {@link #displayGroups} 查询已发送的全部成员。
     */
    @Deprecated
    public static LinkedHashMap<Identifier, NameTagDisplay> displays(Entity observee, ServerPlayer observer) {
        return NameTagRegistry.displays(observee, observer);
    }

    /**
     * 上次为该观察者同步的虚拟实体快照。槽按自下而上的顺序排列，各槽内保留成员顺序。
     * 仅包含已发送的成员，刚 attach 或 invalidate 的改动要等同步后才可见。
     * 原有文本行对应单个成员。
     */
    public static LinkedHashMap<Identifier, List<DisplayMember>> displayGroups(Entity observee, ServerPlayer observer) {
        return NameTagRegistry.displayGroups(observee, observer);
    }

    /**
     * 当前挂着的 nametag holder
     *<p>
     * 除非你知道你在做什么，否则请不要调用，更别修改
     */
    @Deprecated
    public static NameTagHolder ofHolder(Entity observee) {
        return NameTagRegistry.ofHolder(observee);
    }
}
