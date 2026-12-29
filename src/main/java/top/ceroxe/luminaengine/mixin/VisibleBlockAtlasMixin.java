package top.ceroxe.luminaengine.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.ceroxe.luminaengine.bridge.BlockAtlas;
import top.ceroxe.luminaengine.bridge.SpriteAnimation;
import top.ceroxe.luminaengine.bridge.SpritePixels;
import top.ceroxe.luminaengine.bridge.VisibleBlockAnimations;

@Mixin(TextureAtlas.class)
abstract class VisibleBlockAtlasMixin implements VisibleBlockAnimations.Atlas {
    @Shadow private List<TextureAtlasSprite> sprites;
    @Shadow private List<SpriteContents.AnimationState> animatedTexturesStates;
    @Unique private final Map<SpriteAnimation, Long> luminaengine$uploaded = new IdentityHashMap<>();
    @Unique private boolean luminaengine$registered;
    @Unique private final Map<SpriteAnimation, Long> luminaengine$pending = new IdentityHashMap<>();
    @Unique private final List<SpriteContents.AnimationState> luminaengine$selection = new ArrayList<>();
    @Unique private boolean luminaengine$deferredUploads;
    @Unique private boolean luminaengine$demandAll;
    @Unique private @Nullable List<SpriteContents.AnimationState> luminaengine$activeUpload;

    @Invoker("uploadAnimationFrames") protected abstract void luminaengine$uploadAnimations();

    @Inject(method = "clearTextureData", at = @At("HEAD"))
    private void resetAnimationDemand(CallbackInfo ci) {
        luminaengine$pending.clear();
        luminaengine$uploaded.clear();
        luminaengine$selection.clear();
        luminaengine$registered = false;
        luminaengine$deferredUploads = false;
        luminaengine$demandAll = false;
    }

    @WrapOperation(method = "cycleAnimationFrames", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/texture/TextureAtlas;uploadAnimationFrames()V"))
    private void scheduleAtlasUpload(TextureAtlas texture, Operation<Void> upload) {
        if (BlockAtlas.TEXTURE_LOCATION.equals(texture.location())) {
            if (VisibleBlockAnimations.enabled()) {
                luminaengine$deferredUploads = true;
                return;
            }
            if (luminaengine$deferredUploads) {
                luminaengine$flushDemand();
                return;
            }
        }
        upload.call(texture);
    }

    @ModifyExpressionValue(method = "uploadAnimationFrames", at = @At(value = "FIELD", target =
            "Lnet/minecraft/client/renderer/texture/TextureAtlas;animatedTexturesStates:Ljava/util/List;"), require = 2, allow = 2)
    private List<SpriteContents.AnimationState> uploadSelectedStates(List<SpriteContents.AnimationState> all) {
        return luminaengine$activeUpload != null ? luminaengine$activeUpload : all;
    }

    @Override public void luminaengine$demand(SpriteAnimation animation) {
        luminaengine$registerAnimations();
        // Models cached across a reload may still carry the retired animation state.
        if (!luminaengine$uploaded.containsKey(animation)) {
            luminaengine$demandAll = true;
            return;
        }
        // Resolve the revision at upload. A texture tick may occur between extraction and submission.
        luminaengine$pending.putIfAbsent(animation, 0L);
    }

    @Unique private void luminaengine$registerAnimations() {
        if (luminaengine$registered) return;
        for (var sprite : sprites) {
            var animation = ((SpritePixels) sprite.contents()).luminaengine$animation();
            if (animation != null) luminaengine$uploaded.put(animation, null);
        }
        luminaengine$registered = true;
    }

    @Override public void luminaengine$demandAll() { luminaengine$demandAll = true; }

    @Override public void luminaengine$flushDemand() {
        if (!VisibleBlockAnimations.enabled()) {
            if (luminaengine$deferredUploads) {
                for (var state : animatedTexturesStates) ((VisibleBlockAnimations.State) state).luminaengine$redraw();
                luminaengine$uploadAnimations();
                luminaengine$deferredUploads = false;
                luminaengine$uploaded.clear();
                luminaengine$registered = false;
            }
            luminaengine$pending.clear();
            luminaengine$demandAll = false;
            return;
        }
        luminaengine$deferredUploads = true;
        if (luminaengine$demandAll) {
            luminaengine$registerAnimations();
            for (var animation : luminaengine$uploaded.keySet()) luminaengine$pending.putIfAbsent(animation, 0L);
        }
        for (var demand : luminaengine$pending.entrySet()) {
            var animation = demand.getKey();
            long revision = animation.revision();
            demand.setValue(revision);
            var last = luminaengine$uploaded.get(animation);
            if (last != null && last == revision) continue;
            ((VisibleBlockAnimations.State) animation.clock()).luminaengine$redraw();
            luminaengine$selection.add((SpriteContents.AnimationState) animation.clock());
        }
        if (!luminaengine$selection.isEmpty()) {
            luminaengine$activeUpload = luminaengine$selection;
            try {
                luminaengine$uploadAnimations();
                luminaengine$uploaded.putAll(luminaengine$pending);
            } finally {
                luminaengine$activeUpload = null;
                luminaengine$selection.clear();
            }
        }
        luminaengine$pending.clear();
        luminaengine$demandAll = false;
    }
}
