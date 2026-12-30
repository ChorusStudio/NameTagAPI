package com.perry.nametagapi.mixin;

import net.minecraft.network.syncher.SynchedEntityData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SynchedEntityData.class)
public interface SynchedEntityDataAccessor {
    /** 仅读取字段值，包含当前等于默认值的字段。 */
    @Accessor("itemsById")
    SynchedEntityData.DataItem<?>[] nametagapi$itemsById();
}
