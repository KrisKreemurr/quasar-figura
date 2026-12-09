package org.figuramc.figura.mixin.render;

import net.minecraft.client.renderer.texture.TextureManager;
import org.figuramc.figura.model.rendering.texture.FiguraTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Quasar MC: marks when TextureManager.close() (game exit) is iterating its texture map, so Figura textures closed
 * from inside that loop don't remove themselves from the same map (ConcurrentModificationException on exit).
 */
@Mixin(TextureManager.class)
public class TextureManagerCloseMixin {
    @Inject(method = "close", at = @At("HEAD"))
    private void figura$closeStart(CallbackInfo ci) {
        FiguraTexture.textureManagerClosing = true;
    }

    @Inject(method = "close", at = @At("RETURN"))
    private void figura$closeEnd(CallbackInfo ci) {
        FiguraTexture.textureManagerClosing = false;
    }
}
