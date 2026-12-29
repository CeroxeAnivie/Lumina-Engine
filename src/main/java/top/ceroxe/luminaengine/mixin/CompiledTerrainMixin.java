package top.ceroxe.luminaengine.mixin;

import java.util.Map;
import java.util.List;
import net.minecraft.client.renderer.chunk.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.*;

@Mixin(CompiledSectionMesh.class)
abstract class CompiledTerrainMixin implements CompiledTerrain, OpticalFallbackMesh.Owner,
        SectionDrawBindings.Owner, VisibleBlockAnimations.Mesh {
    @Unique private VisibleBlockAnimations.Usage luminaengine$animationUsage;
    @Override public VisibleBlockAnimations.Usage luminaengine$animationUsage() { return luminaengine$animationUsage; }
    @Unique private SectionDrawBindings luminaengine$drawBindings;
    @Override public SectionDrawBindings luminaengine$drawBindings() { return luminaengine$drawBindings; }
    @Override public void luminaengine$drawBindings(SectionDrawBindings bindings) { luminaengine$drawBindings = bindings; }
    @Unique private OpticalFallbackMesh luminaengine$opticalFallback = OpticalFallbackMesh.EMPTY;
    @Override public OpticalFallbackMesh luminaengine$opticalFallback() { return luminaengine$opticalFallback; }
    @Unique private Map<ChunkSectionLayer, TerrainMesh> luminaengine$meshes = Map.of();
    @Unique private TerrainMesh[] luminaengine$meshIndex = new TerrainMesh[CompiledTerrain.LAYER_COUNT];
    @Unique private boolean luminaengine$complete;
    @Unique private List<OpticalMediumMesh> luminaengine$opticalMedia=List.of();

    @Inject(method = "<init>", at = @At("RETURN"))
    private void capture(TranslucencyPointOfView view, SectionCompiler.Results results, CallbackInfo ci) {
        luminaengine$animationUsage = VisibleBlockAnimations.capture(results.renderedLayers.values());
        luminaengine$opticalFallback=((OpticalFallbackMesh.Owner)(Object)results).luminaengine$opticalFallback();
        var snapshot=(Object)results instanceof TerrainCompileSnapshot prepared
                ?prepared.luminaengine$takeTerrain():CompiledTerrain.capture(results);
        luminaengine$meshes=snapshot.luminaengine$meshes();
        luminaengine$meshIndex=snapshot.luminaengine$meshIndex();
        luminaengine$complete=snapshot.luminaengine$complete();
        luminaengine$opticalMedia=snapshot.luminaengine$opticalMedia();
    }
    @Inject(method = "hasRenderableLayers", at = @At("RETURN"), cancellable = true)
    private void includeFallbackOnlySection(org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> result) {
        if (!result.getReturnValueZ() && !luminaengine$opticalFallback.isEmpty()) result.setReturnValue(true);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void closeFallback(CallbackInfo ci) { luminaengine$opticalFallback = OpticalFallbackMesh.EMPTY; }
    @Override public Map<ChunkSectionLayer, TerrainMesh> luminaengine$meshes() { return luminaengine$meshes; }
    @Override public TerrainMesh[] luminaengine$meshIndex() { return luminaengine$meshIndex; }
    @Override public boolean luminaengine$complete() { return luminaengine$complete; }
    @Override public List<OpticalMediumMesh> luminaengine$opticalMedia(){return luminaengine$opticalMedia;}
}
