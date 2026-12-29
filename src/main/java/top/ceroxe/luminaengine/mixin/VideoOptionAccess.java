package top.ceroxe.luminaengine.mixin;

import java.util.function.Function;
import net.minecraft.client.OptionInstance;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Read vanilla presentation metadata; all updates still go through OptionInstance.set. */
@Mixin(OptionInstance.class)
public interface VideoOptionAccess<T> {
    @Accessor("caption") Component luminaengine$caption();
    @Accessor("initialValue") T luminaengine$initial();
    @Accessor("toString") Function<T, Component> luminaengine$format();
    @Accessor("tooltip") OptionInstance.TooltipSupplier<T> luminaengine$tooltip();
}
