package com.perry.nametagapi.api;

import com.perry.nametagapi.NameTagConfig;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/**
 * 一个槽的定义。实现 {@link TextTag} 或 {@link DisplayTag} 中的一种。
 * 所有回调在服务端线程只读执行。可以查询快照，不能增删标签、刷新、发送效果或修改模板。
 * 回调抛出异常或结果非法时，该槽本轮对该观察者隐藏，下一轮重新判断。
 */
public sealed interface Tag permits TextTag, DisplayTag {
    /** 每轮对追踪宿主的其他玩家判断。隐身、队伍和权限由调用方决定。 */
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
