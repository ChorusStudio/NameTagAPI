package com.perry.nametagapi.mixin;

import com.perry.nametagapi.impl.DisplaySource;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Display.class)
public abstract class DisplayMixin extends Entity implements DisplaySource.Holder {
    @Unique
    private DisplaySource nametagapi$displaySource;

    protected DisplayMixin(EntityType<?> type, Level level) {
        super(type, level);
    }

    @Override
    public DisplaySource nametagapi$source(boolean create) {
        if (create && this.nametagapi$displaySource == null) {
            this.nametagapi$displaySource = new DisplaySource((Display) (Object) this);
        }
        return this.nametagapi$displaySource;
    }

    @Inject(method = "onSyncedDataUpdated(Lnet/minecraft/network/syncher/EntityDataAccessor;)V", at = @At("TAIL"))
    private void nametagapi$onDataChanged(EntityDataAccessor<?> key, CallbackInfo ci) {
        if (this.nametagapi$displaySource != null) {
            this.nametagapi$displaySource.dataChanged(key);
        }
    }

    // yaw / pitch 不是同步字段。只在 Display 上覆盖继承的方法，保留原版的角度校验和限幅。
    @Override
    public void setXRot(float angle) {
        float before = this.getXRot();
        super.setXRot(angle);
        if (this.nametagapi$displaySource != null && before != this.getXRot()) {
            this.nametagapi$displaySource.rotationChanged();
        }
    }

    @Override
    public void setYRot(float angle) {
        float before = this.getYRot();
        super.setYRot(angle);
        if (this.nametagapi$displaySource != null && before != this.getYRot()) {
            this.nametagapi$displaySource.rotationChanged();
        }
    }
}
