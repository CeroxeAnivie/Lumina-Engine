package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import top.ceroxe.luminaengine.terrain.TerrainTranslucency;

@Mixin(MeshData.class)
abstract class TerrainMeshSortingMixin implements TerrainTranslucency.Owner {
    @Unique private @Nullable TerrainTranslucency luminaengine$preparedSort;

    @Override public @Nullable TerrainTranslucency luminaengine$translucency() { return luminaengine$preparedSort; }
    @Override public void luminaengine$translucency(TerrainTranslucency geometry) { luminaengine$preparedSort = geometry; }

    @WrapOperation(method = "sortQuads", at = @At(value = "INVOKE", target =
            "Lcom/mojang/blaze3d/vertex/MeshData$SortState;buildSortedIndexBuffer(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;Lcom/mojang/blaze3d/vertex/VertexSorting;)Lcom/mojang/blaze3d/vertex/ByteBufferBuilder$Result;"))
    private @Nullable ByteBufferBuilder.Result captureTerrain(MeshData.SortState state, ByteBufferBuilder target,
            VertexSorting sorting, Operation<ByteBufferBuilder.Result> build) {
        TerrainTranslucency geometry = null;
        if (sorting instanceof TerrainTranslucency.Camera) {
            geometry = luminaengine$preparedSort;
            if (geometry == null) geometry = TerrainTranslucency.capture((MeshData)(Object)this);
            if (geometry != null) ((TerrainTranslucency.Owner)(Object)state).luminaengine$translucency(geometry);
        }
        var result = build.call(state, target, sorting);
        if (result != null && geometry != null) geometry.uploaded((TerrainTranslucency.Camera)sorting);
        return result;
    }
}
