package top.ceroxe.luminaengine.mixin;

import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.core.particles.ParticleOptions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.ceroxe.luminaengine.lighting.BlockParticleSource;
import top.ceroxe.luminaengine.lighting.ParticleEmitter;

@Mixin(ParticleEngine.class)
abstract class ParticleSourceMixin {
    @Inject(method = "createParticle", at = @At("RETURN"))
    private void source(ParticleOptions options, double x, double y, double z, double xa, double ya, double za,
                        CallbackInfoReturnable<Particle> result) {
        var origin = BlockParticleSource.current();
        if (origin != null && result.getReturnValue() instanceof ParticleEmitter emitter) {
            emitter.luminaengine$blockSource(origin);
            BlockParticleSource.attributedParticle();
        }
    }
}
