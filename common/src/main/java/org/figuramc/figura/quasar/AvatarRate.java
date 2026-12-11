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

    private static int builds, replays, frames;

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
        current = c.batch(type, primary);
    }

    public static boolean recording() { return current != null; }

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
        private int key = -1;
        private long time;
        private boolean valid;

        /** Whether this draw can reuse the recording instead of building the avatar. */
        public boolean canReplay(int key, boolean extraPass, long interval) {
            if (!valid || key != this.key) return false;
            if (extraPass) return true;
            return interval > 0 && System.nanoTime() - time < interval;
        }

        public void begin(int key, PoseStack.Pose p) {
            used = 0;
            for (Batch b : batches) b.count = 0;
            this.key = key;
            this.valid = true;
            pose.set(p.pose());
            normal.set(p.normal());
            time = System.nanoTime();
            recording = this;
            current = null;
            builds++;
        }

        public void end() {
            if (recording == this) recording = null;
            current = null;
        }

        public void invalidate() {
            valid = false;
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
            return b;
        }

        /** Writes the recording moved to pose {@code p}: same order as the normal path (primary, then secondary). */
        public void replay(PoseStack.Pose p, FiguraBufferSource bufferSource) {
            replays++;
            delta.set(p.pose()).mul(new Matrix4f(pose).invert());
            deltaN.set(p.normal()).mul(new Matrix3f(normal).invert());
            Matrix4f m = delta;
            Matrix3f n = deltaN;
            for (int pass = 0; pass < 2; pass++) {
                boolean primary = pass == 0;
                for (int bi = 0; bi < used; bi++) {
                    Batch b = batches.get(bi);
                    if (b.primary != primary || b.count == 0) continue;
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
            line = String.format(java.util.Locale.ROOT, "Avatar updates: %.2f builds/frame, %.2f reused/frame (%d%% reused) | own %s, others %s",
                    builds / (double) frames, replays / (double) frames, total > 0 ? Math.round(100.0 * replays / total) : 0,
                    label(true), label(false));
            builds = replays = frames = 0;
            windowStart = now;
        }
        return line;
    }

    private static String label(boolean self) {
        long iv = intervalNanos(self);
        return iv == 0 ? "every frame" : Math.round(1e9 / iv) + "/s";
    }
}
