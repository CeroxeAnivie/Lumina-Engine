package top.ceroxe.luminaengine.renderer;

import java.nio.ByteBuffer;

/** Owned test readback; never part of the production API or presentation path. */
record FrameSnapshot(long frameSequence,long renderedSceneRevision,ByteBuffer pixels) { }
