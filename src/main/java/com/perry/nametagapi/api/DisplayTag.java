package com.perry.nametagapi.api;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.List;

/**
 * 一个槽可容纳多个 Display。整组只参与一次可见性判断、优先级排序和高度计算，
 * 每个成员保留自己的跟随配置。除 PlayerFollow.BODY 外，发送时叠加槽的抬升量。
 * 非玩家宿主只能使用 PlayerFollow.NONE，动态列表违反此限制时按回调失败处理。
 * <p>
 * 所有观察者共用固定成员时，推荐用 {@link DisplayGroup#builder()} 构建 {@link DisplayGroup}。
 * 需要按观察者提供不同成员时，实现 {@link #parts} 和 {@link #updateIntervalTicks}。
 */
@FunctionalInterface
public non-sealed interface DisplayTag extends Tag {
    /**
     * 按成员顺序返回该观察者的 Display，空列表表示暂不显示，也不占用高度。
     * {@link #updateIntervalTicks} 控制成员列表的求值间隔，已选成员的同步字段独立更新。
     * 可复用 Display 和列表，保持成员 key 稳定。框架读取期间不能修改列表。
     */
    List<DisplayPart> parts(Entity host, ServerPlayer viewer);
}
