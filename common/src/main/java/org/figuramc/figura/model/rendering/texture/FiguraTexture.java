package org.figuramc.figura.model.rendering.texture;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.GpuFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import org.figuramc.figura.FiguraMod;
import org.figuramc.figura.avatar.Avatar;
import org.figuramc.figura.ducks.NativeImageExtension;
import org.figuramc.figura.lua.LuaNotNil;
import org.figuramc.figura.lua.LuaWhitelist;
import org.figuramc.figura.lua.docs.LuaMethodDoc;
import org.figuramc.figura.lua.docs.LuaMethodOverload;
import org.figuramc.figura.lua.docs.LuaTypeDoc;
import org.figuramc.figura.math.matrix.FiguraMat4;
import org.figuramc.figura.math.vector.FiguraVec2;
import org.figuramc.figura.math.vector.FiguraVec3;
import org.figuramc.figura.math.vector.FiguraVec4;
import org.figuramc.figura.mixin.render.TextureManagerAccessor;
import org.figuramc.figura.utils.ColorUtils;
import org.figuramc.figura.utils.FiguraIdentifier;
import org.figuramc.figura.utils.LuaUtils;
import org.jetbrains.annotations.NotNull;
import org.luaj.vm2.LuaError;
import org.luaj.vm2.LuaFunction;
import org.luaj.vm2.LuaValue;
import org.lwjgl.BufferUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;

@LuaWhitelist
@LuaTypeDoc(
        name = "Texture",
        value = "texture"
)
// 26.4: AbstractTexture/SimpleTexture are gone. The texture is its own TextureHandle, registered through an
// ExternalTextureProvider; the GPU texture is kept and rewritten on upload, recreated only when the size changes.
public class FiguraTexture implements TextureHandle {

    private final Identifier location;
    private com.mojang.renderpearl.api.textures.@org.jetbrains.annotations.Nullable GpuTexture texture;
    private com.mojang.renderpearl.api.textures.@org.jetbrains.annotations.Nullable GpuTextureView textureView;
    private com.mojang.renderpearl.api.textures.GpuSampler sampler = RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST);

    /**
     * The ID of the texture, used to register to Minecraft.
     */
    private boolean registered = false;
    private boolean dirty = true;
    private boolean modified = false;
    private final String name;
    private final Avatar owner;

    /**
     * Native image holding the texture data for this texture.
     */
    private final NativeImage nativeImageTexture;
    private NativeImage backup;
    private boolean isClosed = false;

    public FiguraTexture(Avatar owner, String name, byte[] data) {
        this.location = (new FiguraIdentifier("avatar_tex/" + owner.owner + "/" + UUID.randomUUID()));

        // Read image from wrapper
        NativeImage image;
        try {
            ByteBuffer wrapper = BufferUtils.createByteBuffer(data.length);
            wrapper.put(data);
            wrapper.rewind();
            image = NativeImage.read(wrapper);
        } catch (IOException e) {
            FiguraMod.LOGGER.error("", e);
            image = new NativeImage(1, 1, true);
        }

        this.nativeImageTexture = image;
        this.name = name;
        this.owner = owner;
    }

    public FiguraTexture(Avatar owner, String name, int width, int height) {
        this.location = (new FiguraIdentifier("avatar_tex/" + owner.owner + "/" + UUID.randomUUID()));
        this.nativeImageTexture = new NativeImage(width, height, true);
        this.name = name;
        this.owner = owner;
    }

    public FiguraTexture(Avatar owner, String name, NativeImage image) {
        this.location = (new FiguraIdentifier("avatar_tex/" + owner.owner + "/custom/" + UUID.randomUUID()));
        this.nativeImageTexture = image;
        this.name = name;
        this.owner = owner;
    }

    @Override
    public com.mojang.renderpearl.api.textures.GpuTextureView textureView() {
        if (textureView == null)
            uploadIfDirty(false, false);
        return textureView;
    }

    @Override
    public com.mojang.renderpearl.api.textures.GpuSampler sampler() {
        return sampler;
    }

    // the names the rest of Figura uses
    public com.mojang.renderpearl.api.textures.GpuTextureView getTextureView() {
        return textureView();
    }

    public com.mojang.renderpearl.api.textures.GpuSampler getSampler() {
        return sampler;
    }

    // Quasar MC: set while TextureManager.close() runs (see TextureManagerCloseMixin)
    public static volatile boolean textureManagerClosing = false;

    public void closeFromRenderThread() {
        Minecraft.getInstance().execute(this::close);
    }

    public void close() {
        // Make sure it doesn't close twice (minecraft tries to close the texture when reloading textures
        if (isClosed) return;

        isClosed = true;

        // Close native images
        if (nativeImageTexture != null)
            nativeImageTexture.close();
        if (backup != null)
            backup.close();

        if (textureView != null)
            textureView.close();
        if (texture != null)
            texture.close();
        textureView = null;
        texture = null;
        // Quasar MC: TextureManager.close() (game exit) closes every texture while iterating byPath; removing from
        // the map inside that loop threw a ConcurrentModificationException ("Shutdown failure!" crash report). The
        // whole map is discarded on exit anyway, so skip the removal then. (Minecraft.execute() runs immediately on
        // the render thread, so deferring with it did not help.) Only remove the entry if it is still this texture:
        // a reloaded avatar may have registered a new texture under the same name.
        // (Texture ids carry a random UUID, so the entry under this id is always this texture.)
        if (!textureManagerClosing && registered)
            Minecraft.getInstance().getTextureManager().release(this.getLocation());
    }

    public void uploadIfDirty(boolean clamp, boolean blur) {
        if (!registered) {
            Minecraft.getInstance().getTextureManager().registerProvider(this.getLocation(),
                    new ExternalTextureProvider(this, (id, dir) -> {}));
            registered = true;
        }

        if (dirty && !isClosed && nativeImageTexture != null) {
            dirty = false;
            quasarPartialAlpha = null; // Quasar MC: contents changed, check again

            AddressMode addressMode = clamp ? AddressMode.CLAMP_TO_EDGE : AddressMode.REPEAT;
            FilterMode filterMode = blur ? FilterMode.LINEAR : FilterMode.NEAREST;
            this.sampler = RenderSystem.getSamplerCache().getSampler(addressMode, addressMode, filterMode, filterMode, false);

            this.doLoad(nativeImageTexture);
        }
    }

    protected void doLoad(NativeImage nativeImage) {
        GpuDevice gpuDevice = RenderSystem.getDevice();
        if (this.texture == null || this.texture.getWidth(0) != nativeImage.getWidth() || this.texture.getHeight(0) != nativeImage.getHeight()) {
            if (this.textureView != null)
                this.textureView.close();
            if (this.texture != null)
                this.texture.close();
            this.texture = gpuDevice.createTexture(this.location::toString, 5, GpuFormat.RGBA8_UNORM, nativeImage.getWidth(), nativeImage.getHeight(), 1, 1);
            this.textureView = gpuDevice.createTextureView(this.texture);
        }
        nativeImage.writeToGpuTexture(gpuDevice.createCommandEncoder(), this.texture);
    }

    public void writeTexture(Path dest) throws IOException {
        nativeImageTexture.writeToFile(dest);
    }

    private void backupImage() {
        this.modified = true;
        if (this.backup == null)
            backup = copy();
    }

    public NativeImage copy() {
        NativeImage image = new NativeImage(nativeImageTexture.format(), nativeImageTexture.getWidth(), nativeImageTexture.getHeight(), true);
        image.copyFrom(nativeImageTexture);
        return image;
    }

    /** Quasar MC: whether any pixel is see-through but not fully clear (needs blending); null = not checked yet. */
    private Boolean quasarPartialAlpha;

    /**
     * Quasar MC: true when some pixel would blend (alpha between the shader's 0.1 cutout and fully solid). Without such
     * pixels a translucent render type draws exactly like cutout, which needs no back-to-front sorting.
     */
    public boolean quasarHasPartialAlpha() {
        Boolean known = quasarPartialAlpha;
        if (known != null) return known;
        boolean partial = false;
        if (nativeImageTexture == null || isClosed) {
            partial = true;
        } else {
            NativeImageExtension img = (NativeImageExtension) (Object) nativeImageTexture;
            int w = nativeImageTexture.getWidth(), h = nativeImageTexture.getHeight();
            outer:
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int a = img.figura$getPixelABGR(x, y) >>> 24;
                    if (a >= 26 && a < 255) { partial = true; break outer; }
                }
            }
        }
        quasarPartialAlpha = partial;
        return partial;
    }

    public int getWidth() {
        return nativeImageTexture.getWidth();
    }

    public int getHeight() {
        return nativeImageTexture.getHeight();
    }

    public Identifier getLocation() {
        return this.location;
    }


    // -- lua stuff -- // 


    private FiguraVec4 parseColor(String method, Object r, Double g, Double b, Double a) {
        return LuaUtils.parseVec4(method, r, g, b, a, 0, 0, 0, 1);
    }

    @LuaWhitelist
    @LuaMethodDoc("texture.get_name")
    public String getName() {
        return name;
    }

    @LuaWhitelist
    @LuaMethodDoc("texture.get_path")
    public String getPath() {
        return getLocation().toString();
    }

    @LuaWhitelist
    @LuaMethodDoc("texture.get_dimensions")
    public FiguraVec2 getDimensions() {
        return FiguraVec2.of(getWidth(), getHeight());
    }

    @LuaWhitelist
    @LuaMethodDoc(
            overloads = @LuaMethodOverload(
                    argumentTypes = {Integer.class, Integer.class},
                    argumentNames = {"x", "y"}
            ),
            value = "texture.get_pixel")
    public FiguraVec4 getPixel(int x, int y) {
        try {
            return ColorUtils.abgrToRGBA(((NativeImageExtension)(Object) nativeImageTexture).figura$getPixelABGR(x, y));
        } catch (Exception e) {
            throw new LuaError(e.getMessage());
        }
    }

    @LuaWhitelist
    @LuaMethodDoc(
            overloads = {
                    @LuaMethodOverload(
                            argumentTypes = {Integer.class, Integer.class, FiguraVec3.class},
                            argumentNames = {"x", "y", "rgb"}
                    ),
                    @LuaMethodOverload(
                            argumentTypes = {Integer.class, Integer.class, FiguraVec4.class},
                            argumentNames = {"x", "y", "rgba"}
                    ),
                    @LuaMethodOverload(
                            argumentTypes = {Integer.class, Integer.class, Double.class, Double.class, Double.class, Double.class},
                            argumentNames = {"x", "y", "r", "g", "b", "a"}
                    )
            },
            aliases = "pixel",
            value = "texture.set_pixel")
    public FiguraTexture setPixel(int x, int y, Object r, Double g, Double b, Double a) {
        try {
            backupImage();
            ((NativeImageExtension)(Object) nativeImageTexture).figura$setPixelABGR(x, y, ColorUtils.rgbaToIntABGR(parseColor("setPixel", r, g, b, a)));
            return this;
        } catch (Exception e) {
            throw new LuaError(e.getMessage());
        }
    }

    @LuaWhitelist
    public FiguraTexture pixel(int x, int y, Object r, Double g, Double b, Double a) {
        return setPixel(x, y, r, g, b, a);
    }

    @LuaWhitelist
    @LuaMethodDoc(
            overloads = {
                    @LuaMethodOverload(
                            argumentTypes = {Integer.class, Integer.class, Integer.class, Integer.class, FiguraVec3.class},
                            argumentNames = {"x", "y", "width", "height", "rgb"}
                    ),
                    @LuaMethodOverload(
                            argumentTypes = {Integer.class, Integer.class, Integer.class, Integer.class, FiguraVec4.class},
                            argumentNames = {"x", "y", "width", "height", "rgba"}
                    ),
                    @LuaMethodOverload(
                            argumentTypes = {Integer.class, Integer.class, Integer.class, Integer.class, Double.class, Double.class, Double.class, Double.class},
                            argumentNames = {"x", "y", "width", "height", "r", "g", "b", "a"}
                    )
            },
            value = "texture.fill")
    public FiguraTexture fill(int x, int y, int width, int height, Object r, Double g, Double b, Double a) {
        try {
            backupImage();
            nativeImageTexture.fillRect(x, y, width, height, ColorUtils.rgbaToIntABGR(parseColor("fill", r, g, b, a)));
            return this;
        } catch (Exception e) {
            throw new LuaError(e.getMessage());
        }
    }

    @LuaWhitelist
    @LuaMethodDoc("texture.update")
    public FiguraTexture update() {
        this.dirty = true;
        return this;
    }

    @LuaWhitelist
    @LuaMethodDoc("texture.restore")
    public FiguraTexture restore() {
        if (modified) {
            this.nativeImageTexture.copyFrom(backup);
            this.modified = false;
        }
        return this;
    }

    @LuaWhitelist
    @LuaMethodDoc("texture.save")
    public String save() {
        try {
            return Base64.getEncoder().encodeToString(((NativeImageExtension)(Object) nativeImageTexture).figura$asByteArray());
        } catch (Exception e) {
            throw new LuaError(e.getMessage());
        }
    }

    @LuaWhitelist
    @LuaMethodDoc(
            overloads = @LuaMethodOverload(
                    argumentTypes = {Integer.class, Integer.class, Integer.class, Integer.class, LuaFunction.class},
                    argumentNames = {"x", "y", "width", "height", "func"}
            ),
            value = "texture.apply_func"
    )
    public FiguraTexture applyFunc(int x, int y, int width, int height, @LuaNotNil LuaFunction function) {
        for (int i = y; i < y + height; i++) {
            for (int j = x; j < x + width; j++) {
                FiguraVec4 color = getPixel(j, i);
                LuaValue result = function.call(owner.luaRuntime.typeManager.javaToLua(color).arg1(), LuaValue.valueOf(j), LuaValue.valueOf(i));
                if (!result.isnil() && result.isuserdata(FiguraVec4.class))
                    setPixel(j, i, result.checkuserdata(FiguraVec4.class), null, null, null);
            }
        }
        return this;
    }

    @LuaWhitelist
    @LuaMethodDoc(
            overloads = @LuaMethodOverload(
                    argumentTypes = {Integer.class, Integer.class, Integer.class, Integer.class, FiguraMat4.class, Boolean.class},
                    argumentNames = {"x", "y", "width", "height", "matrix", "clip"}
            ),
            value = "texture.apply_matrix"
    )
    public FiguraTexture applyMatrix(int x, int y, int width, int height, @LuaNotNil FiguraMat4 matrix, boolean clip) {
        for (int i = y; i < y + height; i++) {
            for (int j = x; j < x + width; j++) {
                FiguraVec4 color = getPixel(j, i);
                color.transform(matrix);

                if (clip) {
                    color.x = Math.max(0, Math.min(color.x, 1));
                    color.y = Math.max(0, Math.min(color.y, 1));
                    color.z = Math.max(0, Math.min(color.z, 1));
                    color.w = Math.max(0, Math.min(color.w, 1));
                }

                setPixel(j, i, color, null, null, null);
            }
        }
        return this;
    }

    @LuaWhitelist
    public Object __index(String arg) {
        return "name".equals(arg) ? name : null;
    }

    @Override
    public String toString() {
        return name + " (" + getWidth() + "x" + getHeight() + ") (Texture)";
    }
}