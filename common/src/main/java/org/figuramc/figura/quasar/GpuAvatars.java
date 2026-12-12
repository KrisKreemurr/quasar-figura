package org.figuramc.figura.quasar;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;
import org.figuramc.figura.FiguraMod;
import org.figuramc.figura.avatar.Avatar;
import org.figuramc.figura.math.matrix.FiguraMat3;
import org.figuramc.figura.math.matrix.FiguraMat4;
import org.figuramc.figura.model.FiguraModelPart;
import org.figuramc.figura.model.rendering.Vertex;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Quasar MC: Figura avatars drawn from meshes kept on the GPU (spike, stage 1 of claude/figura-gpu-avatars.md).
 *
 * <p>Each avatar's eligible parts (plain cutout texture, not skinned, drawn in full) are uploaded once, in each part's
 * own space, grouped by render type. Every draw only uploads a small table: per part its matrix, color, light,
 * overlay and UV transform; parts not drawn this time get an all-zero matrix and vanish in the vertex shader.
 * Anything else keeps Figura's normal CPU path. Switched on by an empty file {@code figura-gpu} in the game folder.</p>
 */
public final class GpuAvatars {
    private GpuAvatars() {}

    public static final int MAX_PARTS = 504;
    private static final int PART_BYTES = 128;

    private static final VertexFormat FORMAT = VertexFormat.builder(0)
            .addAttribute("Position", GpuFormat.RGB32_FLOAT)
            .addAttribute("UV0", GpuFormat.RG32_FLOAT)
            .addAttribute("Normal", GpuFormat.RGB32_FLOAT)
            .addAttribute("PartIndex", GpuFormat.R32_SINT)
            .build();
    private static final int STRIDE = FORMAT.getVertexSize();

    /// GPU variant of each vanilla pipeline a drawn render type uses (cutout, translucent, ...), same state/defines
    private static final Map<RenderPipeline, RenderPipeline> PIPELINES = new IdentityHashMap<>();
    private static boolean failed;

    private static RenderPipeline gpuPipeline(RenderPipeline base) {
        return PIPELINES.computeIfAbsent(base, b -> b.toBuilder()
                .withLocation(Identifier.parse("figura:pipeline/gpu_avatar_" + b.getLocation().getPath().replace('/', '_')))
                .withVertexShader(Identifier.parse("figura:core/gpu_avatar"))
                .withVertexBinding(0, FORMAT)
                .withBindGroupLayout(BindGroupLayout.builder().withUniform("FiguraParts", UniformType.UNIFORM_BUFFER).build())
                .build());
    }

    // ---- switch ----
    private static boolean enabled;
    private static long lastCheck;

    public static boolean enabled() {
        long now = System.nanoTime();
        if (now - lastCheck > 2_000_000_000L) {
            lastCheck = now;
            boolean was = enabled;
            try {
                enabled = !failed && new java.io.File(Minecraft.getInstance().gameDirectory, "figura-gpu").exists();
            } catch (Throwable t) {
                enabled = false;
            }
            if (enabled != was) FiguraMod.LOGGER.info("Quasar MC: Figura GPU avatars {}", enabled ? "ON" : "off");
        }
        return enabled;
    }

    // ---- draws collected while the feature renderer builds a group, executed in its render pass ----
    public record Draw(GpuBuffer vertices, int vertexCount, GpuBufferSlice parts, PreparedRenderType renderType) {}

    /** Set by FiguraFeatureRenderer around building a group; null = not inside the feature pass (GUI etc.): CPU path. */
    public static List<Draw> currentDraws;

    public static boolean active() {
        return currentDraws != null && enabled();
    }

    // ---- per avatar ----
    private record Segment(FiguraModelPart part, int texture, RenderType renderType) {}

    private static final class Group {
        final RenderType renderType;
        final List<Segment> segments = new ArrayList<>();
        GpuBuffer buffer;
        int vertexCount;

        Group(RenderType renderType) {
            this.renderType = renderType;
        }
    }

    private static final class Mesh {
        final Map<Segment, Integer> slots = new LinkedHashMap<>();
        final Map<Segment, List<Vertex>> vertices = new java.util.HashMap<>();
        final Map<RenderType, Group> groups = new IdentityHashMap<>();
        boolean dirty;
        boolean full;
        ByteBuffer table = MemoryUtil.memCalloc(MAX_PARTS * PART_BYTES).order(ByteOrder.nativeOrder());
        int used; // parts written this draw

        void close() {
            for (Group g : groups.values())
                if (g.buffer != null) g.buffer.close();
            groups.clear();
            if (table != null) MemoryUtil.memFree(table);
            table = null;
        }
    }

    private static final Map<Avatar, Mesh> MESHES = new WeakHashMap<>();

    /** Forget an avatar's GPU meshes (avatar unloaded or reloaded). */
    public static void forget(Avatar avatar) {
        Mesh m = MESHES.remove(avatar);
        if (m != null) RenderSystem.queueFencedTask(m::close);
    }

    /** Start of one avatar draw. */
    public static void beginPass(Avatar avatar) {
        Mesh m = MESHES.get(avatar);
        if (m == null || m.table == null) return;
        // every part hidden until drawn (all-zero matrix)
        MemoryUtil.memSet(MemoryUtil.memAddress(m.table), 0, (long) MAX_PARTS * PART_BYTES);
        m.used = 0;
    }

    /**
     * Draws one part's texture from the GPU mesh instead of the CPU path. Returns false if it can't (the caller then
     * pushes the vertices as usual).
     */
    public static boolean push(Avatar avatar, FiguraModelPart part, int texture, RenderType renderType, List<Vertex> vertices,
                               FiguraMat4 pm, FiguraMat3 um, double uScale, double vScale,
                               float r, float g, float b, float a, int light, int overlay) {
        if (failed || part == null || texture < 0 || vertices == null || vertices.isEmpty()) return false;
        Mesh m = MESHES.computeIfAbsent(avatar, k -> new Mesh());
        if (m.table == null) return false;
        Segment seg = new Segment(part, texture, renderType);
        Integer slot = m.slots.get(seg);
        if (slot == null) {
            if (m.slots.size() >= MAX_PARTS) {
                m.full = true;
                return false;
            }
            slot = m.slots.size();
            m.slots.put(seg, slot);
            m.vertices.put(seg, vertices);
            m.groups.computeIfAbsent(renderType, Group::new).segments.add(seg);
            m.dirty = true;
        } else if (m.vertices.get(seg) != vertices) {
            m.vertices.put(seg, vertices); // a script replaced the part's vertices: upload again
            m.dirty = true;
        }

        ByteBuffer t = m.table;
        int o = slot * PART_BYTES;
        // mat4, column major (std140)
        t.putFloat(o, (float) pm.v11); t.putFloat(o + 4, (float) pm.v21); t.putFloat(o + 8, (float) pm.v31); t.putFloat(o + 12, (float) pm.v41);
        t.putFloat(o + 16, (float) pm.v12); t.putFloat(o + 20, (float) pm.v22); t.putFloat(o + 24, (float) pm.v32); t.putFloat(o + 28, (float) pm.v42);
        t.putFloat(o + 32, (float) pm.v13); t.putFloat(o + 36, (float) pm.v23); t.putFloat(o + 40, (float) pm.v33); t.putFloat(o + 44, (float) pm.v43);
        t.putFloat(o + 48, (float) pm.v14); t.putFloat(o + 52, (float) pm.v24); t.putFloat(o + 56, (float) pm.v34); t.putFloat(o + 60, (float) pm.v44);
        // color
        t.putFloat(o + 64, r); t.putFloat(o + 68, g); t.putFloat(o + 72, b); t.putFloat(o + 76, a);
        // light (block, sky) and overlay (u, v)
        t.putInt(o + 80, light & 0xFFFF); t.putInt(o + 84, (light >>> 16) & 0xFFFF);
        t.putInt(o + 88, overlay & 0xFFFF); t.putInt(o + 92, (overlay >>> 16) & 0xFFFF);
        // UV rows: u' = um11*u*uScale + um12*v*vScale + um13
        t.putFloat(o + 96, (float) (um.v11 * uScale)); t.putFloat(o + 100, (float) (um.v12 * vScale)); t.putFloat(o + 104, (float) um.v13); t.putFloat(o + 108, 0f);
        t.putFloat(o + 112, (float) (um.v21 * uScale)); t.putFloat(o + 116, (float) (um.v22 * vScale)); t.putFloat(o + 120, (float) um.v23); t.putFloat(o + 124, 0f);
        m.used++;
        gpuParts++;
        return true;
    }

    // ---- F3 ----
    private static long gpuParts, gpuDraws, statFrames, statStart;
    private static String line = "GPU avatars: off";

    /** Once per frame (FiguraTimings.endFrame). */
    public static void endFrame() {
        statFrames++;
    }

    public static String f3Line() {
        long now = System.nanoTime();
        if (now - statStart > 2_000_000_000L) {
            long f = Math.max(1, statFrames);
            int meshes = 0, slots = 0;
            for (Mesh m : MESHES.values()) {
                meshes += m.groups.size();
                slots += m.slots.size();
            }
            line = failed ? "GPU avatars: FAILED (see log), CPU path"
                    : !enabled ? "GPU avatars: off (create an empty figura-gpu file in the game folder)"
                    : String.format(java.util.Locale.ROOT, "GPU avatars: ON, %.1f parts/frame on GPU, %.1f draws/frame, %d avatars, %d meshes, %d part slots",
                    (double) gpuParts / f, (double) gpuDraws / f, MESHES.size(), meshes, slots);
            gpuParts = gpuDraws = statFrames = 0;
            statStart = now;
        }
        return line;
    }

    /** End of one avatar draw: upload new meshes if needed, the part table, and queue the GPU draws. */
    public static void endPass(Avatar avatar) {
        List<Draw> out = currentDraws;
        Mesh m = MESHES.get(avatar);
        if (out == null || m == null || m.table == null || m.used == 0) return;
        try {
            if (m.dirty) rebuild(m);
            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
            GpuBufferSlice parts = encoder.transientMemory().uploadGpu(m.table, 256, GpuBuffer.USAGE_UNIFORM);
            for (Group g : m.groups.values()) {
                if (g.buffer == null || g.vertexCount == 0) continue;
                // index storage must exist before the render pass opens
                RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).getBuffer(g.vertexCount / 4 * 6);
                out.add(new Draw(g.buffer, g.vertexCount, parts, g.renderType.prepare()));
                gpuDraws++;
            }
        } catch (Throwable t) {
            fail("preparing a GPU avatar draw", t);
        }
    }

    private static void rebuild(Mesh m) {
        m.dirty = false;
        for (Group g : m.groups.values()) {
            int verts = 0;
            for (Segment s : g.segments) verts += m.vertices.get(s).size();
            if (g.buffer != null) {
                GpuBuffer old = g.buffer;
                RenderSystem.queueFencedTask(old::close);
                g.buffer = null;
            }
            g.vertexCount = 0;
            if (verts == 0) continue;
            ByteBuffer data = MemoryUtil.memAlloc(verts * STRIDE).order(ByteOrder.nativeOrder());
            try {
                for (Segment s : g.segments) {
                    int slot = m.slots.get(s);
                    for (Vertex v : m.vertices.get(s)) {
                        data.putFloat(v.x).putFloat(v.y).putFloat(v.z);
                        data.putFloat(v.u).putFloat(v.v);
                        data.putFloat(v.nx).putFloat(v.ny).putFloat(v.nz);
                        data.putInt(slot);
                    }
                }
                data.flip();
                g.buffer = RenderSystem.getDevice().createBuffer(() -> "Figura GPU avatar", GpuBuffer.USAGE_VERTEX, data);
                g.vertexCount = verts - verts % 4;
            } finally {
                MemoryUtil.memFree(data);
            }
        }
    }

    // ---- drawing (inside the feature renderer's render pass) ----
    public static void execute(RenderPass pass, List<Draw> draws) {
        if (draws == null || draws.isEmpty() || failed) return;
        try {
            RenderSystem.AutoStorageIndexBuffer quads = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            for (Draw d : draws) {
                int indices = d.vertexCount() / 4 * 6;
                pass.pushDebugGroup(() -> "Figura GPU avatar");
                pass.setPipeline(RenderSystem.getCompiledPipeline(gpuPipeline(d.renderType().pipelineProvider().apply(null)), pass.activeSubpass()));
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("DynamicTransforms", d.renderType().dynamicTransforms());
                for (PreparedRenderType.Texture tex : d.renderType().textures())
                    pass.setUniform(tex.name(), tex.textureView(), tex.sampler());
                pass.setUniform("FiguraParts", d.parts());
                pass.setVertexBuffer(0, d.vertices().slice());
                pass.setIndexBuffer(quads.getBuffer(), quads.type());
                pass.drawIndexed(indices, 1, 0, 0, 0);
                pass.popDebugGroup();
            }
        } catch (Throwable t) {
            fail("drawing a GPU avatar", t);
        }
    }

    private static void fail(String what, Throwable t) {
        if (!failed) FiguraMod.LOGGER.error("Quasar MC: Figura GPU avatars failed while {}; back to the CPU path", what, t);
        failed = true;
        enabled = false;
    }

    /** RenderType of Figura's plain cutout layer for this texture, or null. */
    public static boolean isPlainCutout(RenderType type, Identifier texture) {
        return type != null && texture != null && type == net.minecraft.client.renderer.rendertype.RenderTypes.entityCutout(texture);
    }
}
