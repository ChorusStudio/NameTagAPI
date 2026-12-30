package com.perry.nametagapi.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.concurrent.atomic.AtomicInteger;

@Mixin(Entity.class)
public interface EntityAccessor {
    @Accessor("levelCallback")
    EntityInLevelCallback nametagapi$levelCallback();

    @Accessor("ENTITY_COUNTER")
    static AtomicInteger nametagapi$entityCounter() {
        throw new AssertionError();
    }
}
