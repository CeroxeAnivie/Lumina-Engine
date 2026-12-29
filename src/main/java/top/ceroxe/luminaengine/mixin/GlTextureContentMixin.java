package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.opengl.GlTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import top.ceroxe.luminaengine.bridge.GpuTextureContent;

@Mixin(GlTexture.class)
abstract class GlTextureContentMixin implements GpuTextureContent {
    @Unique private long luminaengine$contentRevision;

    @Override public long luminaengine$contentRevision(){return luminaengine$contentRevision;}
    @Override public void luminaengine$written(){luminaengine$contentRevision++;}
}
