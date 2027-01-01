package com.perry.nametagapi.mixin;

import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Entity.class)
public interface EntityAccessor {
    @Accessor("levelCallback")
    EntityInLevelCallback nametagapi$levelCallback();

    @Accessor("DATA_SHARED_FLAGS_ID")
    static EntityDataAccessor<Byte> nametagapi$sharedFlags() {
        throw new AssertionError();
    }
}
