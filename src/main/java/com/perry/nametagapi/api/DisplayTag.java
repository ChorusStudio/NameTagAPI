package com.perry.nametagapi.api;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.List;

/**
 * 一个槽可容纳多个 Display。整组只参与一次可见性判断、优先级排序和高度计算，
 * 成员的位置与样式由调用方在 Display 上设置，API 在发送时叠加槽的抬升量。
 * <p>
 * 所有观察者共用固定成员时，推荐用 {@link #builder()} 构建 {@link DisplayGroup}。
 * 需要按观察者提供不同成员时，实现 {@link #parts} 和 {@link #updateIntervalTicks}。
 */
@FunctionalInterface
public interface DisplayTag extends NameTag {
    /**
     * 按成员顺序返回该观察者的 Display，空列表表示暂不显示，也不占用高度。
     * {@link #updateIntervalTicks} 控制成员列表的求值间隔，已选成员的同步字段独立更新。
     * 重复调用时应复用 Display，保持成员 key 稳定。不要在此回调里增删宿主的标签。
     */
    List<DisplayPart> parts(Entity observee, ServerPlayer observer);

    /** 兼容旧版文本接口。Display 的文本及样式直接取自各成员。 */
    @Override
    default Component content(Entity observee, ServerPlayer observer) {
        return Component.empty();
    }

    static DisplayGroup.Builder builder() {
        return new DisplayGroup.Builder();
    }
}
