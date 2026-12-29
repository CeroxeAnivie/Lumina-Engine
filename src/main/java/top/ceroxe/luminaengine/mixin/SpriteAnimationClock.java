package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import top.ceroxe.luminaengine.bridge.SpriteAnimation;
import top.ceroxe.luminaengine.bridge.VisibleBlockAnimations;

@Mixin(SpriteContents.AnimationState.class)
abstract class SpriteAnimationClock implements SpriteAnimation.Clock, VisibleBlockAnimations.State {
    @Shadow private int frame;
    @Shadow private int subFrame;
    @Shadow private boolean isDirty;

    @Override public int luminaengine$frame() { return frame; }
    @Override public int luminaengine$subFrame() { return subFrame; }
    @Override public void luminaengine$redraw() { isDirty = true; }
}
