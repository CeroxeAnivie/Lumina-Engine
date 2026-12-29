package top.ceroxe.luminaengine.bridge;

import net.minecraft.client.renderer.SubmitNodeStorage;

/** Render-thread rendezvous after the world's last CPU vertex and before its shared GPU upload. */
public interface WorldFeatureUpload {
    void luminaengine$beforeUpload(SubmitNodeStorage nodes, Runnable ready);

    interface Vertices {
        void luminaengine$finishVertices();
        void luminaengine$sortWorldTranslucency(boolean enabled);
    }
}
