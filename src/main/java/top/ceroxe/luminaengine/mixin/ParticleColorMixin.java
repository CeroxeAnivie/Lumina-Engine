package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import top.ceroxe.luminaengine.lighting.*;

@Mixin(SingleQuadParticle.class)
abstract class ParticleColorMixin implements ParticleColorAccess {
    @Shadow protected float rCol, gCol, bCol, alpha;
    @Shadow protected TextureAtlasSprite sprite;
    @Shadow public abstract float getQuadSize(float partialTick);
    @Override public int luminaengine$emissionColor() {
        return EmissionColors.tint(EmissionColors.sprite(sprite), rCol, gCol, bCol);
    }
    @Override public float luminaengine$emissionHalfSize(float partialTick) { return getQuadSize(partialTick); }
    @Override public float luminaengine$emissionAlpha() { return alpha; }
}
