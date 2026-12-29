package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.ceroxe.luminaengine.bridge.TerrainVertexFrames;
import top.ceroxe.luminaengine.bridge.TerrainRoughness;

/** MC/Indigo already pass the final normal here, but BLOCK's fast writer discards it. */
@Mixin(BufferBuilder.class)
abstract class TerrainNormalBuilderMixin implements TerrainVertexFrames.Builder, top.ceroxe.luminaengine.bridge.TerrainSurfaceFlags.Writer,TerrainRoughness.Writer {
    @Unique private TerrainRoughness.Capture luminaengine$roughness;
    @Override public boolean luminaengine$capturesRoughness(){return luminaengine$terrainCapture;}
    @Override public void luminaengine$roughnessQuad(net.minecraft.client.renderer.texture.TextureAtlasSprite sprite){
        if(!luminaengine$terrainCapture)return;
        var contents=sprite.contents();
        byte kind=((TerrainRoughness.Sprite)(Object)contents).luminaengine$roughnessKind();
        if(kind==0)return;
        if(luminaengine$roughness==null)luminaengine$roughness=new TerrainRoughness.Capture();
        luminaengine$roughness.add(vertices,contents.name(),kind==2);
    }
    @Unique private java.util.BitSet luminaengine$emissive;
    @Unique private java.util.BitSet luminaengine$rasterOnly;
    @Override public void luminaengine$rasterOnlyQuads(int first,int count){
        if(luminaengine$rasterOnly==null)luminaengine$rasterOnly=new java.util.BitSet();
        luminaengine$rasterOnly.set(first,first+count);
    }
    @Override public void luminaengine$emissiveVertices(int first,int count){
        if(luminaengine$emissive==null)luminaengine$emissive=new java.util.BitSet();
        luminaengine$emissive.set(first,first+count);
    }
    @Shadow private int vertices;
    @Shadow @Final private boolean blockFormat;
    @Unique private boolean luminaengine$terrainCapture;
    @Unique private TerrainVertexFrames.Capture luminaengine$normals;
    @Override public void luminaengine$captureTerrainNormals(){luminaengine$terrainCapture=blockFormat;}
    @Unique private void luminaengine$normal(int vertex,float x,float y,float z){
        if(!luminaengine$terrainCapture)return;
        if(luminaengine$normals==null)luminaengine$normals=new TerrainVertexFrames.Capture();
        luminaengine$normals.vertex(vertex,x,y,z);
    }
    @Inject(method="addVertex(FFFIFFIIFFF)V",at=@At("HEAD"))
    private void capture(float x,float y,float z,int color,float u,float v,int overlay,int light,float nx,float ny,float nz,CallbackInfo ci){
        luminaengine$normal(vertices,nx,ny,nz);
    }
    @Inject(method="setNormal(FFF)Lcom/mojang/blaze3d/vertex/VertexConsumer;",at=@At("HEAD"))
    private void captureChained(float x,float y,float z,CallbackInfoReturnable<VertexConsumer> cir){
        if(vertices>0)luminaengine$normal(vertices-1,x,y,z);
    }
    @Inject(method="build",at=@At("RETURN"))
    private void attach(CallbackInfoReturnable<MeshData> cir){
        var mesh=cir.getReturnValue();
        if(mesh!=null){
            if(luminaengine$normals!=null)((TerrainVertexFrames.Mesh)mesh).luminaengine$normals(luminaengine$normals);
            if(luminaengine$emissive!=null)((top.ceroxe.luminaengine.bridge.TerrainSurfaceFlags.Mesh)mesh).luminaengine$emissiveVertices(luminaengine$emissive);
            if(luminaengine$rasterOnly!=null)((top.ceroxe.luminaengine.bridge.TerrainSurfaceFlags.Mesh)mesh).luminaengine$rasterOnlyQuads(luminaengine$rasterOnly);
            if(luminaengine$roughness!=null)((TerrainRoughness.Mesh)mesh).luminaengine$roughness(luminaengine$roughness);
        }
        luminaengine$normals=null;luminaengine$emissive=null;luminaengine$rasterOnly=null;luminaengine$roughness=null;
    }
}
