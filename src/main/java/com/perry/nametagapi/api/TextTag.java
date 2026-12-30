package com.perry.nametagapi.api;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/** 每位观察者看到一行文字，成员 key 为 {@code main}。 */
@FunctionalInterface
public non-sealed interface TextTag extends Tag {
    /** 可见时按 {@link #updateIntervalTicks} 求值。不能返回 null，空文字仍占一行。 */
    Component content(Entity host, ServerPlayer viewer);

    /** 文字不透明度，按无符号字节解释（0–255）。 */
    default byte textOpacity(ServerPlayer viewer) {
        return (byte) 255;
    }

    /** 背景色（ARGB），null 表示使用原版默认。 */
    default Integer backgroundColor(ServerPlayer viewer) {
        return null;
    }

    /** 文字能否透过方块显示。 */
    default SeeThroughStatus seeThroughStatus(ServerPlayer viewer) {
        return SeeThroughStatus.ALWAYS;
    }
}
