package top.ceroxe.luminaengine.mixin;

import com.mojang.blaze3d.vertex.MeshData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.TerrainVertexFrames;
import top.ceroxe.luminaengine.bridge.TerrainRoughness;

@Mixin(MeshData.class)
abstract class TerrainNormalMeshMixin implements TerrainVertexFrames.Mesh,top.ceroxe.luminaengine.bridge.TerrainSurfaceFlags.Mesh,TerrainRoughness.Mesh {
    @Unique private TerrainRoughness.Capture luminaengine$roughness;
    @Override public void luminaengine$roughness(TerrainRoughness.Capture capture){luminaengine$roughness=capture;}
    @Override public TerrainRoughness.Capture luminaengine$takeRoughness(){var capture=luminaengine$roughness;luminaengine$roughness=null;return capture;}
    @Unique private java.util.BitSet luminaengine$emissive;
    @Override public void luminaengine$emissiveVertices(java.util.BitSet value){luminaengine$emissive=value;}
    @Override public java.util.BitSet luminaengine$takeEmissiveVertices(){var value=luminaengine$emissive;luminaengine$emissive=null;return value;}
    @Unique private java.util.BitSet luminaengine$rasterOnly;
    @Override public void luminaengine$rasterOnlyQuads(java.util.BitSet value){luminaengine$rasterOnly=value;}
    @Override public java.util.BitSet luminaengine$takeRasterOnlyQuads(){var value=luminaengine$rasterOnly;luminaengine$rasterOnly=null;return value;}
    @Unique private TerrainVertexFrames.Capture luminaengine$normals;
    public void luminaengine$normals(TerrainVertexFrames.Capture value){luminaengine$normals=value;}
    public TerrainVertexFrames.Capture luminaengine$takeNormals(){var value=luminaengine$normals;luminaengine$normals=null;return value;}
    @Inject(method="close",at=@At("HEAD"))
    private void release(CallbackInfo ci){luminaengine$normals=null;luminaengine$emissive=null;luminaengine$rasterOnly=null;luminaengine$roughness=null;}
}
