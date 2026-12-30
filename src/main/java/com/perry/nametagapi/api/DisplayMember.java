package com.perry.nametagapi.api;

import net.minecraft.world.entity.EntityType;

import java.util.UUID;

/**
 * 上次为一位观察者提交的虚拟实体。entityId 和 uuid 与模板不同，重新显示时可能变化。
 * lift 为整个槽的抬升量（格），不包含成员在槽内的局部平移。
 */
public record DisplayMember(String key, EntityType<?> type, int entityId, UUID uuid, float lift) {
}
