package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.SectionUpdateTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.OffscreenTerrain;

/** Chunk/light/block changes already reach this native tracker; borrow its exact invalidation. */
@Mixin(SectionUpdateTracker.class)
abstract class OffscreenDirtyTrackerMixin {
    @Inject(method="setDirty",at=@At("RETURN"))
    private void dirty(int x,int y,int z,boolean player,CallbackInfo ci) {
        OffscreenTerrain.sourceChanged((SectionUpdateTracker)(Object)this,x,y,z);
    }
}
