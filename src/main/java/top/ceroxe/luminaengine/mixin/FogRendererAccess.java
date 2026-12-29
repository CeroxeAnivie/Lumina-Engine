package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(FogRenderer.class)
public interface FogRendererAccess {
    @Accessor("fogEnabled") static boolean luminaengine$fogEnabled() { throw new AssertionError(); }
}
