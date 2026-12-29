package top.ceroxe.luminaengine.lighting;

public interface ParticleEmitter {
    void luminaengine$blockSource(BlockParticleSource source);
    default void luminaengine$capture(DynamicLightBuffer target, float partialTick) { luminaengine$capture(target, partialTick, null); }
    void luminaengine$capture(DynamicLightBuffer target, float partialTick, BlockLightIndex.SectionRange range);
}
