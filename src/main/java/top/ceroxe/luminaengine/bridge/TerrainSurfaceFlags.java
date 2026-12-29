package top.ceroxe.luminaengine.bridge;

import java.util.BitSet;

/** Compile-owned surface metadata for exporting the terrain ray scene. */
public final class TerrainSurfaceFlags {
    private TerrainSurfaceFlags() {}
    public static final long EMISSIVE_MATERIAL=0;
    public interface Writer {
        void luminaengine$emissiveVertices(int first,int count);
        void luminaengine$rasterOnlyQuads(int first,int count);
    }
    public interface Mesh {
        void luminaengine$emissiveVertices(BitSet vertices);
        BitSet luminaengine$takeEmissiveVertices();
        void luminaengine$rasterOnlyQuads(BitSet quads);
        BitSet luminaengine$takeRasterOnlyQuads();
    }
}
