package org.figuramc.figura.utils;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import org.figuramc.figura.mixin.render.TextureAtlasAccessor;
import org.jetbrains.annotations.Nullable;

/**
 * Copies a texture atlas into a NativeImage (the pixels arrive once the GPU has done the copy).
 * 26.4: atlases live in the AtlasManager, not the TextureManager, and texture copies take no callback.
 */
public final class AtlasReadback {
    private AtlasReadback() {}

    /** The atlas with this texture id (textures/atlas/blocks.png) or atlas id (blocks), or null. */
    public static @Nullable TextureAtlas find(Identifier id) {
        TextureAtlas[] found = new TextureAtlas[1];
        Minecraft.getInstance().getAtlasManager().forEach((atlasId, atlas) -> {
            if (found[0] == null && (atlasId.equals(id) || atlas.location().equals(id)))
                found[0] = atlas;
        });
        return found[0];
    }

    /** A new image the atlas's pixels are copied into, or null if {@code id} names no atlas. */
    public static @Nullable NativeImage read(Identifier id) {
        TextureAtlas atlas = find(id);
        if (atlas == null)
            return null;
        TextureAtlasAccessor accessor = (TextureAtlasAccessor) atlas;
        int width = accessor.figura$getWidth();
        int height = accessor.figura$getHeight();
        GpuTexture atlasGpuTexture = atlas.getTexture().texture();
        NativeImage nativeImage = new NativeImage(width, height, false);
        int blockSize = atlasGpuTexture.getFormat().blockSize();
        GpuBuffer gpuBuffer = RenderSystem.getDevice().createBuffer(() -> "Atlas Read Buffer", 9, (long) width * height * blockSize);
        RenderSystem.getDevice().createCommandEncoder().copyTextureToBuffer(atlasGpuTexture, gpuBuffer, 0, 0);
        RenderSystem.queueFencedTask(() -> {
            try (GpuBufferSlice.MappedView readView = gpuBuffer.map(true, false)) {
                for (int k = 0; k < height; k++) {
                    for (int l = 0; l < width; l++) {
                        int m = readView.data().getInt((l + k * width) * blockSize);
                        nativeImage.setPixelABGR(l, height - k - 1, m | 0xFF000000);
                    }
                }
            }
            gpuBuffer.close();
        });
        return nativeImage;
    }
}
