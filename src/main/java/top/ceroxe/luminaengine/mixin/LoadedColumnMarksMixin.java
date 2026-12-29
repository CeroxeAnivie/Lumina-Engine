package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import top.ceroxe.luminaengine.diagnostics.ComponentTiming;
import top.ceroxe.luminaengine.terrain.LoadedColumnMarks;

@Mixin(ClientLevel.class)
abstract class LoadedColumnMarksMixin implements LoadedColumnMarks.Owner {
    @Unique private final LoadedColumnMarks luminaengine$marks = new LoadedColumnMarks();
    @Unique private boolean luminaengine$drainingLights;

    @WrapMethod(method = "pollLightUpdates")
    private void luminaengine$lightDrain(Operation<Void> original) {
        boolean outer = luminaengine$drainingLights;
        luminaengine$drainingLights = true;
        try { original.call(); }
        finally { luminaengine$marks.clear(); luminaengine$drainingLights = outer; }
    }

    @Override public void luminaengine$markLoadedRange(int x0, int y0, int z0, int x1, int y1, int z1) {
        var level = (ClientLevel)(Object)this;
        if (!luminaengine$drainingLights || y0 != level.getMinSectionY() || y1 != level.getMaxSectionY()) {
            level.setSectionRangeDirty(x0, y0, z0, x1, y1, z1);
            return;
        }
        int duplicates = 0;
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
            if (luminaengine$marks.first(x, z)) level.setSectionRangeDirty(x, y0, z, x, y1, z);
            else duplicates++;
        }
        if (ComponentTiming.ENABLED) ComponentTiming.count("chunk.loadSectionMarksAvoided", duplicates * (y1-y0+1L));
    }
}
