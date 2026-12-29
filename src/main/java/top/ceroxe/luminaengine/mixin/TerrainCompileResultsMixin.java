package top.ceroxe.luminaengine.mixin;

import java.util.List;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.CompiledTerrain;
import top.ceroxe.luminaengine.bridge.OpticalFallbackMesh;
import top.ceroxe.luminaengine.bridge.OpticalMediumMesh;
import top.ceroxe.luminaengine.bridge.TerrainCompileSnapshot;

@Mixin(SectionCompiler.Results.class)
abstract class TerrainCompileResultsMixin implements TerrainCompileSnapshot, OpticalFallbackMesh.Owner {
    @Unique private OpticalFallbackMesh luminaengine$opticalFallback = OpticalFallbackMesh.EMPTY;
    @Override public OpticalFallbackMesh luminaengine$opticalFallback() { return luminaengine$opticalFallback; }
    @Override public void luminaengine$opticalFallback(OpticalFallbackMesh mesh) { luminaengine$opticalFallback = mesh; }
    @Unique private CompiledTerrain.Snapshot luminaengine$terrain;
    @Override public void luminaengine$prepareTerrain(List<OpticalMediumMesh> opticalMedia){
        if(luminaengine$terrain==null)luminaengine$terrain=CompiledTerrain.capture((SectionCompiler.Results)(Object)this,opticalMedia);
    }
    @Override public CompiledTerrain luminaengine$takeTerrain(){
        // Custom compile paths may construct Results without invoking SectionCompiler.
        if(luminaengine$terrain==null)luminaengine$terrain=CompiledTerrain.capture((SectionCompiler.Results)(Object)this);
        var result=luminaengine$terrain;luminaengine$terrain=null;return result;
    }
    @Override public void luminaengine$reuseLayers(CompiledTerrain previous){
        if(luminaengine$terrain!=null)luminaengine$terrain=luminaengine$terrain.sharingUnchangedLayers(previous);
    }
    @Inject(method="release",at=@At("HEAD"))
    private void releaseTerrain(CallbackInfo ci){luminaengine$terrain=null;luminaengine$opticalFallback=OpticalFallbackMesh.EMPTY;}
}
