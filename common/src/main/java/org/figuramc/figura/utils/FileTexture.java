package org.figuramc.figura.utils;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;
import org.lwjgl.BufferUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;

// 26.4: DynamicTexture is gone; the image is uploaded once and the GPU texture freed when the manager releases it.
public class FileTexture {

    private final Identifier id;

    private FileTexture(NativeImage image, Identifier id) {
        this.id = id;
        TextureResources resources;
        try (image) {
            resources = TextureResources.from2dImage(id::toString, image);
        }
        Minecraft.getInstance().getTextureManager().registerProvider(id, new ExternalTextureProvider(resources) {
            @Override
            public void releaseTexture(TextureHandle texture) {
                resources.close();
            }
        });
    }

    public static FileTexture of(Path path) throws IOException {
        String s = path.toString();
        Identifier resourceLocation = new FiguraIdentifier("file/" + FiguraIdentifier.formatPath(s));
        return new FileTexture(readImage(path), resourceLocation);
    }

    public static NativeImage readImage(Path path) throws IOException {
        byte[] bytes = IOUtils.readFileBytes(path);
        ByteBuffer wrapper = BufferUtils.createByteBuffer(bytes.length);

        wrapper.put(bytes);
        wrapper.rewind();

        return NativeImage.read(wrapper);
    }

    public Identifier getLocation() {
        return id;
    }
}
