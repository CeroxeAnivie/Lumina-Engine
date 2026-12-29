package top.ceroxe.luminaengine.bridge;

import java.util.List;

/** One native compile result owns one immutable RT snapshot until transfer or cancellation. */
public interface TerrainCompileSnapshot {
    void luminaengine$prepareTerrain(List<OpticalMediumMesh> opticalMedia);
    void luminaengine$reuseLayers(CompiledTerrain previous);
    CompiledTerrain luminaengine$takeTerrain();
}
