package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import top.ceroxe.luminaengine.terrain.TerrainTranslucency;

@Mixin(MeshData.SortState.class)
abstract class TerrainSortStateMixin implements TerrainTranslucency.Owner {
    @Unique private @Nullable TerrainTranslucency luminaengine$translucency;

    @Override public @Nullable TerrainTranslucency luminaengine$translucency() { return luminaengine$translucency; }

    @Override public void luminaengine$translucency(TerrainTranslucency geometry) { luminaengine$translucency = geometry; }

    @WrapOperation(method = {"buildSortedIndexBuffer", "writeSortedIndexBuffer"}, at = @At(value = "INVOKE", target =
            "Lcom/mojang/blaze3d/vertex/VertexSorting;sort(Lcom/mojang/blaze3d/vertex/CompactVectorArray;)[I"))
    private int[] sortTerrain(VertexSorting sorting, CompactVectorArray centroids, Operation<int[]> sort) {
        if (luminaengine$translucency != null && sorting instanceof TerrainTranslucency.Camera camera) {
            return luminaengine$translucency.sort(camera, centroids, centers -> sort.call(sorting, centers));
        }
        return sort.call(sorting, centroids);
    }
}
