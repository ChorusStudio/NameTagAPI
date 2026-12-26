package com.perry.nametagapi.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.concurrent.atomic.AtomicInteger;

/** 1.21.11 的 Entity 构造器使用这个计数器。虚拟实体只占用 id，不需要创建实体。 */
@Mixin(Entity.class)
public interface EntityAccessor {
    @Accessor("levelCallback")
    EntityInLevelCallback nametagapi$levelCallback();

    @Accessor("ENTITY_COUNTER")
    static AtomicInteger entityCounter() {
        throw new AssertionError();
    }
}