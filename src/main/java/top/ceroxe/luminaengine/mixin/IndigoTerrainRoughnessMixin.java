package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadAtlas;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.BlockAtlas;
import top.ceroxe.luminaengine.bridge.TerrainRoughness;

/** Indigo emits directly to BufferBuilder without passing a vanilla BakedQuad. */
@Pseudo
@Mixin(targets="net.fabricmc.fabric.impl.client.indigo.renderer.mesh.QuadViewImpl",remap=false)
abstract class IndigoTerrainRoughnessMixin {
    @Inject(method="buffer(ILcom/mojang/blaze3d/vertex/VertexConsumer;)V",at=@At("HEAD"),remap=false)
    private void captureMaterial(int overlay,VertexConsumer consumer,CallbackInfo ci){
        if(!(consumer instanceof TerrainRoughness.Writer writer)||!writer.luminaengine$capturesRoughness())return;
        var quad=(QuadView)(Object)this;
        if(quad.atlas()!=QuadAtlas.BLOCK)return;
        var finder=BlockAtlas.spriteFinder();
        if(finder!=null)writer.luminaengine$roughnessQuad(finder.find(quad));
    }
}
