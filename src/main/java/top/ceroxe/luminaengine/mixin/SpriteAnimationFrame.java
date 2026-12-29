package top.ceroxe.luminaengine.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import top.ceroxe.luminaengine.bridge.SpriteAnimation;

@Mixin(targets="net.minecraft.client.renderer.texture.SpriteContents$FrameInfo")
public interface SpriteAnimationFrame extends SpriteAnimation.Frame {
    @Accessor("index") int luminaengine$index();
    @Accessor("time") int luminaengine$time();
}
