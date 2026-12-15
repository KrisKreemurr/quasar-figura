package org.figuramc.figura.quasar;

import com.mojang.blaze3d.platform.VideoMode;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.figuramc.figura.config.Configs;
import org.figuramc.figura.utils.FiguraBufferSource;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Quasar MC avatar-rate-1: avatars update ("Spider-Verse on twos") at a capped rate.
 *
 * <p>On an update frame the avatar runs its render scripts and builds its model as usual, and the finished vertices
 * are recorded together with the entity's pose matrix. On the frames in between, nothing runs: the recorded vertices
 * are written again, moved by (new pose × old pose⁻¹), so the avatar still follows the player smoothly (position,
 * body turn, camera) and only its animation steps at the capped rate. Extra passes of the same frame (the player
 * shadow map) always reuse the recording.</p>
 */
public final class AvatarRate {
    private AvatarRate() {}

    /** config index → updates per second; 0 = monitor refresh rate, -1 = every frame */
    private static final int[] RATES = {0, -1, 120, 90, 60, 30, 12};
    private static final int FLOATS = 14;

    private static int builds, replays, frames, gpuDrawsCount;

    // -- GPU reuse (gpu-replay-1): reused builds of opaque/cutout layers are drawn from a GPU copy, moved by one matrix --
    /** One draw of a saved batch from its GPU copy. */
    public record GpuDraw(PreparedRenderType renderType, GpuBufferSlice transforms, GpuBuffer vertices, int vertexCount) {}
    /** Draws of the feature-renderer group being built; set by FiguraFeatureRenderer around buildGroup. */
    public static List<GpuDraw> currentDraws;
    private static boolean gpuFailed;

    static boolean gpuReuseOn() {
        return !gpuFailed && currentDraws != null && Configs.AVATAR_GPU_REUSE.value;
    }

    /** Called by FiguraFeatureRenderer inside the group's render pass. */
    public static void execute(RenderPass pass, List<GpuDraw> draws) {
        if (draws == null || draws.isEmpty() || gpuFailed) return;
        try {
            RenderSystem.AutoStorageIndexBuffer quads = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            for (GpuDraw d : draws) {
                int indices = d.vertexCount() / 4 * 6;
                pass.pushDebugGroup(() -> "Figura reused avatar");
                pass.setPipeline(RenderSystem.getCompiledPipeline(d.renderType().pipelineProvider().apply(null), pass.activeSubpass()));
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("DynamicTransforms", d.transforms());
                for (PreparedRenderType.Texture tex : d.renderType().textures())
                    pass.setUniform(tex.name(), tex.textureView(), tex.sampler());
                pass.setVertexBuffer(0, d.vertices().slice());
                pass.setIndexBuffer(quads.getBuffer(), quads.type());
                pass.drawIndexed(indices, 1, 0, 0, 0);
                pass.popDebugGroup();
            }
        } catch (Throwable t) {
            gpuFail("drawing", t);
        }
    }

    private static void gpuFail(String what, Throwable t) {
        if (!gpuFailed) org.figuramc.figura.FiguraMod.LOGGER.error("Quasar MC: Figura GPU reuse failed while {}; reused builds go back to the CPU path", what, t);
        gpuFailed = true;
    }

    /** Once per rendered frame (FiguraTimings.endFrame), so the F3 line counts per frame, not per wall-clock second. */
    public static void endFrame() { frames++; }
    private static String line = "";
    private static long windowStart;

    /** Nanoseconds between updates, or 0 for every frame. */
    public static long intervalNanos(boolean self) {
        int idx = (self ? Configs.AVATAR_RATE_SELF : Configs.AVATAR_RATE_OTHERS).value;
        int rate = RATES[Math.max(0, Math.min(RATES.length - 1, idx))];
        if (rate < 0) return 0;
        if (rate == 0) {
            VideoMode mode = Minecraft.getInstance().getWindow().getActiveVideoMode();
            rate = mode == null ? 60 : Math.max(30, Math.round(mode.getRefreshRate()));
        }
        return 1_000_000_000L / rate;
    }

    /**
     * Quasar MC crowd-rate-1: other players' avatars update less often the farther they are from the camera, by time,
     * so far avatars keep reusing builds even when the frame rate falls (the plain rate cap stops saving anything once
     * FPS drops below it). Own avatar unchanged. Within 16 blocks: the set rate; to 32: at most 60/s; to 64: 30/s;
     * beyond: 15/s.
     */
    public static long intervalNanos(boolean self, double distSq) {
        long iv = intervalNanos(self);
        if (self || distSq <= 16 * 16) return iv;
        long tier = distSq <= 32 * 32 ? 16_666_667L : distSq <= 64 * 64 ? 33_333_333L : 66_666_667L;
        return Math.max(iv, tier);
    }

    public static long extraIntervalNanos(boolean self, double distSq) {
        return Math.max(extraIntervalNanos(self), intervalNanos(self, distSq));
    }

    /**
     * Extra passes (the player shadow): "Shadow Update Rate" setting. Half of the avatar's rate by default
     * (a soft shadow doesn't show the difference); the build still follows the player every frame through the
     * pose delta. With the avatar at "Every frame", the relative options use the monitor's refresh rate.
     */
    private static final int[] SHADOW = {-2, -1, -4, 60, 30, 15}; // negative = 1/n of the avatar rate

    public static long extraIntervalNanos(boolean self) {
        int idx = Configs.AVATAR_RATE_SHADOW.value;
        int opt = SHADOW[Math.max(0, Math.min(SHADOW.length - 1, idx))];
        long iv = intervalNanos(self);
        if (opt == -1) return iv;
        if (opt > 0) return Math.max(iv, 1_000_000_000L / opt);
        if (iv == 0) {
            VideoMode mode = Minecraft.getInstance().getWindow().getActiveVideoMode();
            iv = 1_000_000_000L / (mode == null ? 60 : Math.max(30, Math.round(mode.getRefreshRate())));
        }
        return iv * -opt;
    }

    public static int key(int filter, boolean translucent, boolean glowing, boolean firstPerson) {
        return filter * 8 + (translucent ? 4 : 0) + (glowing ? 2 : 0) + (firstPerson ? 1 : 0);
    }

    // -- recording (one at a time, render thread) --
    private static Cache recording;
    private static Batch current;

    /** Called by the vertex buffer before writing one render type's vertices. */
    public static void beginBatch(RenderType type, boolean primary) {
        Cache c = recording;
        if (c == null) return;
        Batch b = c.batch(type, primary);
        // gpu-direct-1: opaque/cutout batches of a recorded build go only to the GPU copy, not to the vertex buffer too
        b.direct = gpuReuseOn() && b.gpuEligible();
        current = b;
    }

    public static boolean recording() { return current != null; }

    /** gpu-avatar-2: the cache recording the avatar build in progress (null = this draw isn't recorded). */
    public static Cache recordingCache() { return recording; }

    /** The batch being written is drawn from its GPU copy at the end of the build: skip the vertex buffer. */
    public static boolean directBatch() { return current != null && current.direct; }

    public static void record(float x, float y, float z, float r, float g, float b, float a, float u, float v,
                              int overlay, int light, float nx, float ny, float nz) {
        Batch bt = current;
        if (bt == null) return;
        bt.add(x, y, z, r, g, b, a, u, v, overlay, light, nx, ny, nz);
    }

    /** Something this cache can't reproduce was drawn (pivots, lines, separate parts): don't replay it. */
    public static void invalidateRecording() {
        if (recording != null) recording.valid = false;
    }

    /** One avatar's recording. Lives on its renderer. */
    public static final class Cache {
        private final List<Batch> batches = new ArrayList<>();
        private int used;
        private final Matrix4f pose = new Matrix4f();
        private final Matrix3f normal = new Matrix3f();
        private final Matrix4f delta = new Matrix4f();
        private final Matrix3f deltaN = new Matrix3f();
        private final Matrix4f poseInverse = new Matrix4f();
        private final Matrix3f normalInverse = new Matrix3f();
        private int key = -1;
        private long time;
        private boolean valid;
        /// gpu-avatar-2: the GPU-drawn parts of this build (their own table copy), drawn again on replay
        private GpuAvatars.Snapshot gpu;

        /** Called by GpuAvatars at the end of a recorded build that drew parts on the GPU. */
        public void setGpu(GpuAvatars.Snapshot s) {
            if (gpu != null && gpu != s) gpu.close();
            gpu = s;
        }

        /** Whether this draw can reuse the recording instead of building the avatar. */
        public boolean canReplay(int key, long interval) {
            if (!valid || key != this.key) return false;
            // a build with GPU-drawn parts can only be replayed where those draws can go (and while its meshes exist)
            if (gpu != null && !GpuAvatars.canReplay(gpu)) return false;
            return interval > 0 && System.nanoTime() - time < interval;
        }

        public void begin(int key, PoseStack.Pose p) {
            used = 0;
            for (Batch b : batches) { b.count = 0; b.uploaded = false; }
            this.key = key;
            this.valid = true;
            pose.set(p.pose());
            normal.set(p.normal());
            time = System.nanoTime();
            recording = this;
            current = null;
            builds++;
            if (gpu != null) { gpu.close(); gpu = null; } // this build records its own (if it draws GPU parts)
        }

        public void end() {
            if (recording == this) {
                recording = null;
                drawDirect();
            }
            current = null;
        }

        /** gpu-direct-1: draws this build's direct batches from their (new) GPU copies, unmoved. */
        private void drawDirect() {
            GpuBufferSlice transforms = null;
            for (int bi = 0; bi < used; bi++) {
                Batch b = batches.get(bi);
                if (!b.direct || b.count < 4) continue;
                if (gpuFailed || currentDraws == null) { b.direct = false; continue; }
                try {
                    GpuBuffer buf = b.upload();
                    if (buf == null) continue;
                    if (transforms == null)
                        transforms = RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrixCopy());
                    RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).getBuffer(b.count / 4 * 6);
                    currentDraws.add(new GpuDraw(b.type.prepare(), transforms, buf, b.count - b.count % 4));
                    gpuDrawsCount++;
                } catch (Throwable t) {
                    gpuFail("drawing a new build", t);
                }
            }
        }

        public void invalidate() {
            valid = false;
        }

        /** matrix-skip-2: a build from within {@code interval} that the coming draw will most likely reuse */
        public boolean fresh(long interval) {
            return valid && interval > 0 && System.nanoTime() - time < interval;
        }

        Batch batch(RenderType type, boolean primary) {
            Batch b;
            if (used < batches.size()) {
                b = batches.get(used);
                b.count = 0;
            } else {
                b = new Batch();
                batches.add(b);
            }
            used++;
            b.type = type;
            b.primary = primary;
            b.uploaded = false;
            b.direct = false;
            return b;
        }

        /** Writes the recording moved to pose {@code p}: same order as the normal path (primary, then secondary). */
        public void replay(PoseStack.Pose p, FiguraBufferSource bufferSource) {
            replays++;
            delta.set(p.pose()).mul(poseInverse.set(pose).invert());
            deltaN.set(p.normal()).mul(normalInverse.set(normal).invert());
            Matrix4f m = delta;
            Matrix3f n = deltaN;
            boolean gpu = gpuReuseOn();
            GpuBufferSlice transforms = null;
            // gpu-avatar-2: parts drawn on the GPU in this build are drawn again from its table, moved the same way
            if (this.gpu != null) {
                transforms = RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrixCopy().mul(m));
                GpuAvatars.replay(this.gpu, transforms);
            }
            for (int pass = 0; pass < 2; pass++) {
                boolean primary = pass == 0;
                for (int bi = 0; bi < used; bi++) {
                    Batch b = batches.get(bi);
                    if (b.primary != primary || b.count == 0) continue;
                    if (gpu && b.gpuEligible()) {
                        try {
                            GpuBuffer buf = b.upload();
                            if (buf != null) {
                                if (transforms == null)
                                    transforms = RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrixCopy().mul(m));
                                RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).getBuffer(b.count / 4 * 6);
                                currentDraws.add(new GpuDraw(b.type.prepare(), transforms, buf, b.count - b.count % 4));
                                gpuDrawsCount++;
                                continue;
                            }
                        } catch (Throwable t) {
                            gpuFail("uploading", t);
                            gpu = false;
                        }
                    }
                    VertexConsumer vc = bufferSource.getBuffer(b.type);
                    float[] d = b.data;
                    for (int i = 0, o = 0; i < b.count; i++, o += FLOATS) {
                        float x = d[o], y = d[o + 1], z = d[o + 2];
                        float px = m.m00() * x + m.m10() * y + m.m20() * z + m.m30();
                        float py = m.m01() * x + m.m11() * y + m.m21() * z + m.m31();
                        float pz = m.m02() * x + m.m12() * y + m.m22() * z + m.m32();
                        float nx = d[o + 11], ny = d[o + 12], nz = d[o + 13];
                        float tnx = n.m00() * nx + n.m10() * ny + n.m20() * nz;
                        float tny = n.m01() * nx + n.m11() * ny + n.m21() * nz;
                        float tnz = n.m02() * nx + n.m12() * ny + n.m22() * nz;
                        vc.addVertex(px, py, pz)
                                .setColor(d[o + 3], d[o + 4], d[o + 5], d[o + 6])
                                .setUv(d[o + 7], d[o + 8])
                                .setOverlay(Float.floatToRawIntBits(d[o + 9]))
                                .setLight(Float.floatToRawIntBits(d[o + 10]))
                                .setNormal(tnx, tny, tnz)
                                .setLineWidth(1.0F);
                    }
                }
            }
            bufferSource.endLastBatch();
        }
    }

    static final class Batch {
        RenderType type;
        boolean primary;
        float[] data = new float[FLOATS * 256];
        int count;
        GpuBuffer gpu;
        boolean uploaded;
        /** written only here (not to the vertex buffer); drawn from the GPU copy */
        boolean direct;

        /** Opaque or cutout quads in the entity vertex layout: drawable from a GPU copy in any order. */
        boolean gpuEligible() {
            if (type.hasBlending() || type.sortOnUpload() || type.primitiveTopology() != PrimitiveTopology.QUADS) return false;
            VertexFormat f = type.format();
            return f.contains("Position") && f.contains("Color") && f.contains("UV0") && f.contains("UV1")
                    && f.contains("UV2") && f.contains("Normal") && f.getElements().size() == 6;
        }

        /** The GPU copy of this batch as last recorded (uploaded once per update). */
        GpuBuffer upload() {
            if (uploaded) return gpu;
            if (gpu != null) {
                GpuBuffer old = gpu;
                RenderSystem.queueFencedTask(old::close);
                gpu = null;
            }
            uploaded = true;
            int verts = count - count % 4;
            if (verts == 0) return null;
            VertexFormat f = type.format();
            int stride = f.getVertexSize();
            int oPos = f.getElement("Position").offset(), oCol = f.getElement("Color").offset(), oUv0 = f.getElement("UV0").offset();
            int oUv1 = f.getElement("UV1").offset(), oUv2 = f.getElement("UV2").offset(), oNor = f.getElement("Normal").offset();
            ByteBuffer bytes = MemoryUtil.memCalloc(verts * stride).order(ByteOrder.nativeOrder());
            try {
                long base = MemoryUtil.memAddress(bytes);
                float[] d = data;
                for (int i = 0, o = 0; i < verts; i++, o += FLOATS) {
                    long v = base + (long) i * stride;
                    MemoryUtil.memPutFloat(v + oPos, d[o]);
                    MemoryUtil.memPutFloat(v + oPos + 4, d[o + 1]);
                    MemoryUtil.memPutFloat(v + oPos + 8, d[o + 2]);
                    MemoryUtil.memPutByte(v + oCol, (byte) (int) (d[o + 3] * 255.0F));
                    MemoryUtil.memPutByte(v + oCol + 1, (byte) (int) (d[o + 4] * 255.0F));
                    MemoryUtil.memPutByte(v + oCol + 2, (byte) (int) (d[o + 5] * 255.0F));
                    MemoryUtil.memPutByte(v + oCol + 3, (byte) (int) (d[o + 6] * 255.0F));
                    MemoryUtil.memPutFloat(v + oUv0, d[o + 7]);
                    MemoryUtil.memPutFloat(v + oUv0 + 4, d[o + 8]);
                    int overlay = Float.floatToRawIntBits(d[o + 9]);
                    int light = Float.floatToRawIntBits(d[o + 10]);
                    MemoryUtil.memPutShort(v + oUv1, (short) (overlay & 0xFFFF));
                    MemoryUtil.memPutShort(v + oUv1 + 2, (short) (overlay >>> 16 & 0xFFFF));
                    MemoryUtil.memPutShort(v + oUv2, (short) (light & 0xFFFF));
                    MemoryUtil.memPutShort(v + oUv2 + 2, (short) (light >>> 16 & 0xFFFF));
                    MemoryUtil.memPutByte(v + oNor, normalByte(d[o + 11]));
                    MemoryUtil.memPutByte(v + oNor + 1, normalByte(d[o + 12]));
                    MemoryUtil.memPutByte(v + oNor + 2, normalByte(d[o + 13]));
                }
                gpu = RenderSystem.getDevice().createBuffer(() -> "Figura reused avatar", GpuBuffer.USAGE_VERTEX, bytes);
            } finally {
                MemoryUtil.memFree(bytes);
            }
            return gpu;
        }

        private static byte normalByte(float c) {
            return (byte) ((int) (Math.max(-1F, Math.min(1F, c)) * 127.0F) & 0xFF);
        }

        void add(float x, float y, float z, float r, float g, float b, float a, float u, float v,
                 int overlay, int light, float nx, float ny, float nz) {
            int o = count * FLOATS;
            if (o + FLOATS > data.length) data = java.util.Arrays.copyOf(data, data.length * 2);
            float[] d = data;
            d[o] = x; d[o + 1] = y; d[o + 2] = z;
            d[o + 3] = r; d[o + 4] = g; d[o + 5] = b; d[o + 6] = a;
            d[o + 7] = u; d[o + 8] = v;
            d[o + 9] = Float.intBitsToFloat(overlay);
            d[o + 10] = Float.intBitsToFloat(light);
            d[o + 11] = nx; d[o + 12] = ny; d[o + 13] = nz;
            count++;
        }
    }

    // -- F3 --
    public static String f3Line() {
        long now = System.nanoTime();
        if (now - windowStart >= 1_000_000_000L && frames > 0) {
            int total = builds + replays;
            line = String.format(java.util.Locale.ROOT, "Avatar updates: %.2f builds/frame, %.2f reused/frame (%d%% reused), GPU reuse %s %.1f draws/frame | own %s, others %s, shadow %s",
                    builds / (double) frames, replays / (double) frames, total > 0 ? Math.round(100.0 * replays / total) : 0,
                    gpuFailed ? "FAILED" : Configs.AVATAR_GPU_REUSE.value ? "on" : "off", gpuDrawsCount / (double) frames,
                    label(true), label(false), shadowLabel());
            builds = replays = frames = gpuDrawsCount = 0;
            windowStart = now;
        }
        return line;
    }

    private static String shadowLabel() {
        long iv = extraIntervalNanos(true);
        return iv == 0 ? "every frame" : Math.round(1e9 / iv) + "/s";
    }

    private static String label(boolean self) {
        long iv = intervalNanos(self);
        return iv == 0 ? "every frame" : Math.round(1e9 / iv) + "/s";
    }
}
