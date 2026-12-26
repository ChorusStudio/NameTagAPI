package com.perry.nametagapi.api;

import net.minecraft.world.entity.EntityType;

import java.util.UUID;

/**
 * 观察者看到的一个虚拟实体。entityId 和 uuid 可供自定义发包使用。
 * lift 为整个槽的抬升量（格），不包含成员在槽内的局部平移。
 */
public record DisplayMember(String key, EntityType<?> type, int entityId, UUID uuid, float lift) {
}
