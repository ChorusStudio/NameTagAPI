package com.perry.nametagapi.api;

import com.perry.nametagapi.NameTagConfig;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/**
 * 一个槽的定义。实现 {@link TextTag} 或 {@link DisplayTag} 中的一种。
 * 所有回调在服务端线程执行，可以调用 {@link NameTags}。回调可能对每位观察者分别执行，
 * 挂载、摘除和按槽刷新在本轮结束后按顺序应用。仅需隐藏一行时请使用 {@link #isVisible}。
 * 回调抛出普通异常或返回非法结果时，该槽本轮对该观察者隐藏，已提交的修改请求仍保留。
 */
public sealed interface Tag permits TextTag, DisplayTag {
    /** 玩家宿主是否也参与本槽的可见性判断。默认跳过本人，开启后仍检查 {@link #isVisible}。 */
    default boolean showToSelf() {
        return false;
    }

    /** 每轮对追踪宿主的其他玩家以及明确开启的本人判断。隐身、队伍和权限由调用方决定。 */
    default boolean isVisible(Entity host, ServerPlayer viewer) {
        return true;
    }

    /** 越大越靠近宿主。相同优先级按首次挂载顺序排列。 */
    default int priority(ServerPlayer viewer) {
        return 0;
    }

    /** 为下一槽留出的高度（格）。必须有限且非负，布局时至少留 0.05 格。 */
    default double lineHeight(ServerPlayer viewer) {
        return NameTagConfig.DEFAULT_LINE_HEIGHT;
    }

    /**
     * 内容或成员的求值间隔。正数按服务器 tick 取模，0 仅在初显、恢复、替换或主动刷新时求值。
     * 间隔值可缓存至多 20 tick。可见性、布局、文字样式和已选模板的更新不受此间隔限制。
     */
    default int updateIntervalTicks(ServerPlayer viewer) {
        return 1;
    }
}
