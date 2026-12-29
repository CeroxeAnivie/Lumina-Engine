package top.ceroxe.luminaengine.terrain;

/** Tells extraction whether the shared terrain graph is ready for occlusion queries. */
public interface TerrainVisibility {
    boolean luminaengine$matchesCamera(double x, double y, double z);
}
