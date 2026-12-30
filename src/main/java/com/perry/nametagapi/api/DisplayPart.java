package com.perry.nametagapi.api;

import net.minecraft.world.entity.Display;

import java.util.Objects;

/**
 * 槽内的一个成员。key 非空白，区分大小写且在同一槽内唯一，增删或调整顺序时应保持不变。
 * display 由调用方维护，API 读取其同步数据，另给客户端分配虚拟实体身份。
 */
public record DisplayPart(String key, Display display) {
    public DisplayPart {
        if (Objects.requireNonNull(key, "key").isBlank()) {
            throw new IllegalArgumentException("Display 成员的 key 不能为空");
        }
        Objects.requireNonNull(display, "display");
    }
}
