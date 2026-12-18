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
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;
import org.figuramc.figura.FiguraMod;
import org.figuramc.figura.avatar.Avatar;
import org.figuramc.figura.math.matrix.FiguraMat3;
import org.figuramc.figura.math.matrix.FiguraMat4;
import org.figuramc.figura.model.FiguraModelPart;
import org.figuramc.figura.model.SkinnedMesh;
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
 * Quasar MC: Figura avatars drawn from meshes kept on the GPU (claude/figura-gpu-avatars.md, stages 1-3).
 *
 * <p>Each avatar's eligible parts are uploaded once, in each part's own space (skinned meshes in their armature's
 * rest space, with up to 4 bone indices and weights per vertex), grouped by render type. A build then only fills a
 * table: per part its matrix, color, light, overlay and UV transform, and per bone its skin matrix (and dual
 * quaternion). Parts not drawn this time get an all-zero matrix and vanish in the vertex shader; bending happens in
 * the vertex shader too, so the CPU never touches a vertex. Anything else keeps Figura's normal CPU path.</p>
 *
 * <p>gpu-avatar-2: a build recorded for reuse (AvatarRate) keeps its table in a GPU buffer of its own
 * ({@link Snapshot}); replays and the extra passes of the frame (sun shadow, impostor pictures) draw the same meshes
 * and table again, moved by one matrix. Switched on by an empty file {@code figura-gpu} in the game folder.</p>
 */
public final class GpuAvatars {
    private GpuAvatars() {}

    public static final int MAX_PARTS = 504;
    private static final int PART_BYTES = 128;
    public static final int MAX_BONES = 256;
    private static final int BONE_BYTES = 112;
    private static final int PARTS_SIZE = MAX_PARTS * PART_BYTES;        // 64512, a multiple of 256
    private static final int BONES_OFFSET = PARTS_SIZE;
    private static final int BONES_SIZE = MAX_BONES * BONE_BYTES;        // 28672
    private static final int TABLE_SIZE = BONES_OFFSET + BONES_SIZE;

    private static final VertexFormat FORMAT = VertexFormat.builder(0)
            .addAttribute("Position", GpuFormat.RGB32_FLOAT)
            .addAttribute("UV0", GpuFormat.RG32_FLOAT)
            .addAttribute("Normal", GpuFormat.RGB32_FLOAT)
            .addAttribute("PartIndex", GpuFormat.R32_SINT)
            .addAttribute("BoneIndex", GpuFormat.RGBA16_SINT)
            .addAttribute("BoneWeight", GpuFormat.RGBA32_FLOAT)
            .build();
    private static final int STRIDE = FORMAT.getVertexSize();

    /** Vertex shader of every GPU avatar pipeline (Quasium's player-data modifier keys on it). */
    public static final Identifier VERTEX_SHADER = Identifier.parse("figura:core/gpu_avatar");

    /// GPU variant of each vanilla pipeline a drawn render type uses (cutout, translucent, ...), same state/defines
    private static final Map<RenderPipeline, RenderPipeline> PIPELINES = new IdentityHashMap<>();
    private static boolean failed;

    private static RenderPipeline gpuPipeline(RenderPipeline base) {
        return PIPELINES.computeIfAbsent(base, b -> b.toBuilder()
                .withLocation(Identifier.parse("figura:pipeline/gpu_avatar_" + b.getLocation().getPath().replace('/', '_')))
                .withVertexShader(VERTEX_SHADER)
                .withVertexBinding(0, FORMAT)
                .withBindGroupLayout(BindGroupLayout.builder()
                        .withUniform("FiguraParts", UniformType.UNIFORM_BUFFER)
                        .withUniform("FiguraBones", UniformType.UNIFORM_BUFFER)
                        .build())
                .build());
    }

    // ---- lit-shadows-2: terrain sun shade on GPU-drawn bodies in the main view (Quasium "Shadow Method: Lit") ----
    public static final Identifier LIT_FRAGMENT_SHADER = Identifier.parse("figura:core/gpu_avatar_lit");
    private static final Map<RenderPipeline, RenderPipeline> LIT_PIPELINES = new IdentityHashMap<>();

    private static RenderPipeline litPipeline(RenderPipeline base) {
        return LIT_PIPELINES.computeIfAbsent(base, b -> b.toBuilder()
                .withLocation(Identifier.parse("figura:pipeline/gpu_avatar_lit_" + b.getLocation().getPath().replace('/', '_')))
                .withVertexShader(VERTEX_SHADER)
                .withFragmentShader(LIT_FRAGMENT_SHADER)
                .withVertexBinding(0, FORMAT)
                .withBindGroupLayout(BindGroupLayout.builder()
                        .withUniform("FiguraParts", UniformType.UNIFORM_BUFFER)
                        .withUniform("FiguraBones", UniformType.UNIFORM_BUFFER)
                        .withUniform("ShadowUniforms", UniformType.UNIFORM_BUFFER)
                        .withUniform("BlockSolid", UniformType.UNIFORM_BUFFER)
                        .withUniform("BlockLeaves", UniformType.UNIFORM_BUFFER)
                        .withUniform("BlockSkyHi", UniformType.UNIFORM_BUFFER)
                        .withUniform("TerrainDepth", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("TerrainDepth2", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("FarDepth", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("Inset0", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("Inset1", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("Inset2", UniformType.COMBINED_IMAGE_SAMPLER)
                        .withUniform("Inset3", UniformType.COMBINED_IMAGE_SAMPLER)
                        .build())
                .build());
    }

    /**
     * Set by Quasium (reflection, JDK types): this frame's sun-shadow inputs, the same array it hands Quasar Meshelium
     * (uniforms, 3 block maps, player map, terrain lo, terrain hi, far, entity far, sampler), or null = unlit.
     */
    public static volatile java.util.function.Function<Object, Object[]> shadowProvider;
    /**
     * Set by Quasium: asked while drawing (after its shadow render drew this frame's character maps, players' sharp sun
     * maps that follow each body): {uniforms incl. the character maps, map 0..3, sampler}, or null = terrain shade only.
     */
    public static volatile java.util.function.Function<Object, Object[]> insetProvider;
    private static long insetFrameId = -1;
    private static Object[] insetCache;

    private static Object[] insetFrame() {
        java.util.function.Function<Object, Object[]> p = insetProvider;
        if (p == null || litFailed) return null;
        if (insetFrameId != frameId) {
            insetFrameId = frameId;
            try {
                Object[] f = p.apply(null);
                insetCache = f != null && f.length >= 6 && f[0] instanceof GpuBufferSlice
                        && f[5] instanceof com.mojang.renderpearl.api.textures.GpuSampler ? f : null;
            } catch (Throwable t) {
                insetCache = null;
            }
        }
        return insetCache;
    }

    /** Set when a main-view avatar was drawn lit this frame (Quasium then skips its own body-shade pass). */
    public static volatile boolean drewLit;
    private static long frameId, litFrameId = -1;
    private static Object[] litCache;
    private static boolean litFailed;

    /** This frame's shadow inputs for the main view (asked once per frame), or null. */
    private static Object[] litFrame() {
        java.util.function.Function<Object, Object[]> p = shadowProvider;
        if (p == null || litFailed || QuasarRenderPasses.extraPass) return null;
        if (litFrameId != frameId) {
            litFrameId = frameId;
            try {
                Object[] f = p.apply(null);
                litCache = f != null && f.length >= 10 && f[0] instanceof GpuBufferSlice && f[1] instanceof GpuBufferSlice
                        && f[2] instanceof GpuBufferSlice && f[3] instanceof GpuBufferSlice
                        && f[5] instanceof com.mojang.renderpearl.api.textures.GpuTextureView
                        && f[6] instanceof com.mojang.renderpearl.api.textures.GpuTextureView
                        && f[7] instanceof com.mojang.renderpearl.api.textures.GpuTextureView
                        && f[9] instanceof com.mojang.renderpearl.api.textures.GpuSampler ? f : null;
            } catch (Throwable t) {
                litFailed = true;
                litCache = null;
                FiguraMod.LOGGER.error("Quasar MC: lit avatar shadows failed; avatars go back to unlit", t);
            }
        }
        return litCache;
    }

    // ---- switch ----
    private static boolean enabled;
    private static long lastCheck;
    private static volatile boolean recheck;

    /** The setting changed: look again on the next frame instead of within 2 s. */
    public static void settingChanged() { recheck = true; }

    public static boolean enabled() {
        long now = System.nanoTime();
        if (now - lastCheck > 2_000_000_000L || recheck) {
            lastCheck = now;
            recheck = false;
            boolean was = enabled;
            try {
                // Video Settings > Figura > GPU Avatars (the old figura-gpu file in the game folder still works too)
                enabled = !failed && (org.figuramc.figura.config.Configs.AVATAR_GPU.value
                        || new java.io.File(Minecraft.getInstance().gameDirectory, "figura-gpu").exists());
            } catch (Throwable t) {
                enabled = false;
            }
            if (enabled != was) FiguraMod.LOGGER.info("Quasar MC: Figura GPU avatars {}", enabled ? "ON" : "off");
        }
        return enabled;
    }

    // ---- draws collected while the feature renderer builds a group, executed in its render pass ----
    /** {@code transforms} null = the render type's own (this frame's build); else a replay's moved transform. */
    public record Draw(GpuBuffer vertices, int vertexCount, GpuBufferSlice parts, GpuBufferSlice bones,
                       PreparedRenderType renderType, GpuBufferSlice transforms, Object[] lit) {}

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
        final Map<Segment, SkinnedMesh> skins = new java.util.HashMap<>();
        final Map<RenderType, Group> groups = new IdentityHashMap<>();
        /// first bone slot of each armature in the bone table
        final Map<Object, Integer> armatureBase = new IdentityHashMap<>();
        /// pass in which an armature's bones were last written to the table
        final Map<Object, Long> armatureWritten = new IdentityHashMap<>();
        int bonesUsed;
        long pass;
        /// bumped whenever the vertex buffers are replaced: snapshots of older meshes can't be drawn
        int version;
        boolean dirty;
        boolean full;
        ByteBuffer table = MemoryUtil.memCalloc(TABLE_SIZE).order(ByteOrder.nativeOrder());
        int used; // parts written this draw
        final double[] dq = new double[11];
        final FiguraMat4 scratch = FiguraMat4.of();

        void close() {
            version = -1;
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
        if (m != null) {
            m.version = -1; // snapshots of it stop replaying right away
            RenderSystem.queueFencedTask(m::close);
        }
    }

    /** Start of one avatar draw. */
    public static void beginPass(Avatar avatar) {
        Mesh m = MESHES.get(avatar);
        if (m == null || m.table == null) return;
        // every part hidden until drawn (all-zero matrix); bones are only read through drawn parts
        MemoryUtil.memSet(MemoryUtil.memAddress(m.table), 0, PARTS_SIZE);
        m.used = 0;
        m.pass++;
    }

    /** Whether this skinned mesh can be drawn on the GPU (the caller then skips bending it on the CPU). */
    public static boolean canSkin(SkinnedMesh skin) {
        return !failed && skin != null && skin.gpuReady();
    }

    /**
     * Draws one part's texture from the GPU mesh instead of the CPU path. Returns false if it can't (the caller then
     * pushes the vertices as usual). For a skinned mesh, {@code vertices} are its unbent (rest pose) vertices.
     */
    public static boolean push(Avatar avatar, FiguraModelPart part, int texture, RenderType renderType, List<Vertex> vertices,
                               FiguraMat4 pm, FiguraMat3 um, double uScale, double vScale,
                               float r, float g, float b, float a, int light, int overlay, SkinnedMesh skin) {
        if (failed || part == null || texture < 0 || vertices == null || vertices.isEmpty()) return false;
        Mesh m = MESHES.computeIfAbsent(avatar, k -> new Mesh());
        if (m.table == null) return false;

        int mode = 0;
        int base = 0;
        if (skin != null) {
            if (!skin.gpuReady()) return false;
            Object arm = skin.gpuArmature();
            Integer ab = m.armatureBase.get(arm);
            if (ab == null) {
                int count = skin.gpuBoneCount();
                if (m.bonesUsed + count > MAX_BONES) return false; // CPU path for meshes past the bone table
                ab = m.bonesUsed;
                m.armatureBase.put(arm, ab);
                m.bonesUsed += count;
            }
            base = ab;
            Long written = m.armatureWritten.get(arm);
            if (written == null || written != m.pass) {
                writeBones(m, skin, base);
                m.armatureWritten.put(arm, m.pass);
            }
            mode = skin.gpuDualQuat() ? 2 : 1;
        }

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
            if (skin != null) m.skins.put(seg, skin);
            m.groups.computeIfAbsent(renderType, Group::new).segments.add(seg);
            m.dirty = true;
        } else if (m.vertices.get(seg) != vertices) {
            m.vertices.put(seg, vertices); // a script replaced the part's vertices: upload again
            m.dirty = true;
        }

        // a mesh away from its armature's origin: vertices were uploaded in armature space, move them back here
        FiguraMat4 pose = pm;
        if (skin != null && !skin.gpuAtOrigin()) {
            pose = m.scratch.set(pm);
            pose.rightMultiply(skin.gpuMeshRestInverse());
        }

        ByteBuffer t = m.table;
        int o = slot * PART_BYTES;
        putMat4(t, o, pose);
        // color
        t.putFloat(o + 64, r); t.putFloat(o + 68, g); t.putFloat(o + 72, b); t.putFloat(o + 76, a);
        // light (block, sky) and overlay (u, v)
        t.putInt(o + 80, light & 0xFFFF); t.putInt(o + 84, (light >>> 16) & 0xFFFF);
        t.putInt(o + 88, overlay & 0xFFFF); t.putInt(o + 92, (overlay >>> 16) & 0xFFFF);
        // UV rows: u' = um11*u*uScale + um12*v*vScale + um13; .w of the first row = skinning mode (0 rigid, 1 linear, 2 dual quaternion)
        t.putFloat(o + 96, (float) (um.v11 * uScale)); t.putFloat(o + 100, (float) (um.v12 * vScale)); t.putFloat(o + 104, (float) um.v13); t.putFloat(o + 108, mode);
        t.putFloat(o + 112, (float) (um.v21 * uScale)); t.putFloat(o + 116, (float) (um.v22 * vScale)); t.putFloat(o + 120, (float) um.v23); t.putFloat(o + 124, 0f);
        m.used++;
        gpuParts++;
        if (skin != null) gpuSkinned++;
        return true;
    }

    /// mat4, column major (std140)
    private static void putMat4(ByteBuffer t, int o, FiguraMat4 pm) {
        t.putFloat(o, (float) pm.v11); t.putFloat(o + 4, (float) pm.v21); t.putFloat(o + 8, (float) pm.v31); t.putFloat(o + 12, (float) pm.v41);
        t.putFloat(o + 16, (float) pm.v12); t.putFloat(o + 20, (float) pm.v22); t.putFloat(o + 24, (float) pm.v32); t.putFloat(o + 28, (float) pm.v42);
        t.putFloat(o + 32, (float) pm.v13); t.putFloat(o + 36, (float) pm.v23); t.putFloat(o + 40, (float) pm.v33); t.putFloat(o + 44, (float) pm.v43);
        t.putFloat(o + 48, (float) pm.v14); t.putFloat(o + 52, (float) pm.v24); t.putFloat(o + 56, (float) pm.v34); t.putFloat(o + 60, (float) pm.v44);
    }

    /// the armature's skin matrices of this draw (armature space), and each as rotation+translation dual quaternion + scale
    private static void writeBones(Mesh m, SkinnedMesh skin, int base) {
        FiguraMat4[] bones = skin.gpuBoneSkins();
        int count = skin.gpuBoneCount();
        ByteBuffer t = m.table;
        for (int b = 0; b < count && b < bones.length; b++) {
            int o = BONES_OFFSET + (base + b) * BONE_BYTES;
            FiguraMat4 s = bones[b];
            putMat4(t, o, s);
            // dual quaternion (+ scale) per bone, for "Preserve Volume" meshes (cheap: per bone, not per vertex)
            SkinnedMesh.toDualQuaternion(s, m.dq, 0);
            double[] q = m.dq;
            t.putFloat(o + 64, (float) q[0]); t.putFloat(o + 68, (float) q[1]); t.putFloat(o + 72, (float) q[2]); t.putFloat(o + 76, (float) q[3]);
            t.putFloat(o + 80, (float) q[4]); t.putFloat(o + 84, (float) q[5]); t.putFloat(o + 88, (float) q[6]); t.putFloat(o + 92, (float) q[7]);
            t.putFloat(o + 96, (float) q[8]); t.putFloat(o + 100, (float) q[9]); t.putFloat(o + 104, (float) q[10]); t.putFloat(o + 108, 0f);
        }
    }

    // ---- recorded builds (gpu-avatar-2) ----

    private record GroupRef(GpuBuffer buffer, int vertexCount, RenderType renderType) {}

    /** The GPU half of a recorded build: its own copy of the table, and the meshes it was drawn from. */
    public static final class Snapshot {
        private final Mesh mesh;
        private final int version;
        private final GpuBuffer table;
        private final GpuBufferSlice parts, bones;
        private final List<GroupRef> groups;
        private boolean closed;

        private Snapshot(Mesh mesh, int version, GpuBuffer table, GpuBufferSlice parts, GpuBufferSlice bones, List<GroupRef> groups) {
            this.mesh = mesh;
            this.version = version;
            this.table = table;
            this.parts = parts;
            this.bones = bones;
            this.groups = groups;
        }

        /** Frees the table copy once the GPU is done with the frames that drew it. */
        public void close() {
            if (closed) return;
            closed = true;
            GpuBuffer b = table;
            RenderSystem.queueFencedTask(b::close);
        }
    }

    /** Whether a recorded build's GPU half can be drawn again here (meshes unchanged, inside the feature pass). */
    public static boolean canReplay(Snapshot s) {
        return s != null && !s.closed && !failed && currentDraws != null && s.mesh.version == s.version && s.mesh.table != null;
    }

    /** Queues a recorded build's GPU draws again, moved by {@code transforms} (modelview × pose delta). */
    public static void replay(Snapshot s, GpuBufferSlice transforms) {
        List<Draw> out = currentDraws;
        if (!canReplay(s) || out == null) return;
        try {
            for (GroupRef g : s.groups) {
                RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).getBuffer(g.vertexCount / 4 * 6);
                out.add(new Draw(g.buffer, g.vertexCount, s.parts, s.bones, g.renderType.prepare(), transforms, litFrame()));
                gpuDraws++;
            }
            gpuReplays++;
        } catch (Throwable t) {
            fail("replaying a GPU avatar draw", t);
        }
    }

    // ---- F3 ----
    private static long gpuParts, gpuSkinned, gpuDraws, gpuReplays, statFrames, statStart;
    private static String line = "GPU avatars: off";

    /** Once per frame (FiguraTimings.endFrame). */
    public static void endFrame() {
        statFrames++;
        frameId++;
    }

    // cpu-parts-diag-1: parts that fell back to the CPU path in the last 2 s, with the reason
    private static final java.util.Map<String, String> CPU_PARTS = new java.util.LinkedHashMap<>();
    private static String cpuLine = "";

    public static void noteCpuPart(String part, String reason) {
        if (CPU_PARTS.size() < 24) CPU_PARTS.putIfAbsent(part == null ? "?" : part, reason);
    }

    /** cpu-parts-diag-1: second F3 line, the CPU-path parts and why. */
    public static String f3CpuLine() {
        return cpuLine;
    }

    public static String f3Line() {
        long now = System.nanoTime();
        if (now - statStart > 2_000_000_000L) {
            long f = Math.max(1, statFrames);
            int meshes = 0, slots = 0, bones = 0;
            for (Mesh m : MESHES.values()) {
                meshes += m.groups.size();
                slots += m.slots.size();
                bones += m.bonesUsed;
            }
            line = failed ? "GPU avatars: FAILED (see log), CPU path"
                    : !enabled ? "GPU avatars: off (Video Settings > Figura)"
                    : String.format(java.util.Locale.ROOT, "GPU avatars: ON, %.1f parts/frame on GPU (%.1f bent), %.1f draws/frame, %.1f replays/frame, %d avatars, %d meshes, %d parts, %d bones",
                    (double) gpuParts / f, (double) gpuSkinned / f, (double) gpuDraws / f, (double) gpuReplays / f,
                    MESHES.size(), meshes, slots, bones);
            if (CPU_PARTS.isEmpty()) cpuLine = "GPU avatars CPU parts: none";
            else {
                StringBuilder sb = new StringBuilder("GPU avatars CPU parts: ");
                int n = 0;
                for (java.util.Map.Entry<String, String> e : CPU_PARTS.entrySet()) {
                    if (n++ > 0) sb.append(", ");
                    sb.append(e.getKey()).append(" (").append(e.getValue()).append(')');
                }
                cpuLine = sb.toString();
            }
            CPU_PARTS.clear();
            gpuParts = gpuSkinned = gpuDraws = gpuReplays = statFrames = 0;
            statStart = now;
        }
        return line;
    }

    /** End of one avatar draw: upload new meshes if needed, the table, and queue the GPU draws. */
    public static void endPass(Avatar avatar) {
        List<Draw> out = currentDraws;
        Mesh m = MESHES.get(avatar);
        if (out == null || m == null || m.table == null || m.used == 0) return;
        try {
            if (m.dirty) rebuild(m);
            AvatarRate.Cache cache = AvatarRate.recordingCache();
            GpuBufferSlice parts, bones;
            GpuBuffer own = null;
            if (cache != null) {
                // a recorded build: its table must outlive this frame (replays draw it again later)
                m.table.position(0).limit(TABLE_SIZE);
                own = RenderSystem.getDevice().createBuffer(() -> "Figura GPU avatar table", GpuBuffer.USAGE_UNIFORM, m.table);
                m.table.clear();
                parts = own.slice(0, PARTS_SIZE);
                bones = own.slice(BONES_OFFSET, BONES_SIZE);
            } else {
                CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
                parts = encoder.transientMemory().uploadGpu(MemoryUtil.memSlice(m.table, 0, PARTS_SIZE), 256, GpuBuffer.USAGE_UNIFORM);
                bones = encoder.transientMemory().uploadGpu(MemoryUtil.memSlice(m.table, BONES_OFFSET, BONES_SIZE), 256, GpuBuffer.USAGE_UNIFORM);
            }
            List<GroupRef> refs = new ArrayList<>();
            for (Group g : m.groups.values()) {
                if (g.buffer == null || g.vertexCount == 0) continue;
                // index storage must exist before the render pass opens
                RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).getBuffer(g.vertexCount / 4 * 6);
                out.add(new Draw(g.buffer, g.vertexCount, parts, bones, g.renderType.prepare(), null, litFrame()));
                refs.add(new GroupRef(g.buffer, g.vertexCount, g.renderType));
                gpuDraws++;
            }
            if (cache != null) cache.setGpu(new Snapshot(m, m.version, own, parts, bones, refs));
        } catch (Throwable t) {
            fail("preparing a GPU avatar draw", t);
        }
    }

    private static void rebuild(Mesh m) {
        m.dirty = false;
        m.version++;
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
                    SkinnedMesh skin = m.skins.get(s);
                    if (skin == null) {
                        for (Vertex v : m.vertices.get(s)) {
                            data.putFloat(v.x).putFloat(v.y).putFloat(v.z);
                            data.putFloat(v.u).putFloat(v.v);
                            data.putFloat(v.nx).putFloat(v.ny).putFloat(v.nz);
                            data.putInt(slot);
                            data.putShort((short) 0).putShort((short) 0).putShort((short) 0).putShort((short) 0);
                            data.putFloat(0f).putFloat(0f).putFloat(0f).putFloat(0f);
                        }
                        continue;
                    }
                    int base = m.armatureBase.getOrDefault(skin.gpuArmature(), 0);
                    boolean origin = skin.gpuAtOrigin();
                    FiguraMat4 rest = skin.gpuMeshRest();
                    int sources = skin.gpuSourceCount();
                    for (Vertex v : m.vertices.get(s)) {
                        // armature space: the bones' skin matrices apply there
                        double x = v.x, y = v.y, z = v.z, nx = v.nx, ny = v.ny, nz = v.nz;
                        if (!origin) {
                            double px = rest.v11 * x + rest.v12 * y + rest.v13 * z + rest.v14;
                            double py = rest.v21 * x + rest.v22 * y + rest.v23 * z + rest.v24;
                            double pz = rest.v31 * x + rest.v32 * y + rest.v33 * z + rest.v34;
                            double qx = rest.v11 * nx + rest.v12 * ny + rest.v13 * nz;
                            double qy = rest.v21 * nx + rest.v22 * ny + rest.v23 * nz;
                            double qz = rest.v31 * nx + rest.v32 * ny + rest.v33 * nz;
                            x = px; y = py; z = pz; nx = qx; ny = qy; nz = qz;
                        }
                        data.putFloat((float) x).putFloat((float) y).putFloat((float) z);
                        data.putFloat(v.u).putFloat(v.v);
                        data.putFloat((float) nx).putFloat((float) ny).putFloat((float) nz);
                        data.putInt(slot);
                        // influences: bones missing from the export get no weight, the rest renormalized (as on the CPU)
                        int src = v.sourceIndex;
                        short[] idx = new short[4];
                        float[] w = new float[4];
                        float total = 0f;
                        if (src >= 0 && src < sources) {
                            int n = 0; // used influences first: the shader's dual quaternion blend aligns to the first
                            for (int k = 0; k < 4; k++) {
                                int bi = skin.gpuBone(src, k);
                                float wk = skin.gpuWeight(src, k);
                                if (wk <= 0f || !skin.gpuBoneValid(bi)) continue;
                                idx[n] = (short) (base + bi);
                                w[n] = wk;
                                n++;
                                total += wk;
                            }
                        }
                        if (total > 0f) for (int k = 0; k < 4; k++) w[k] /= total;
                        data.putShort(idx[0]).putShort(idx[1]).putShort(idx[2]).putShort(idx[3]);
                        data.putFloat(w[0]).putFloat(w[1]).putFloat(w[2]).putFloat(w[3]);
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
                RenderPipeline base = d.renderType().pipelineProvider().apply(null);
                if (base == null) continue;
                int indices = d.vertexCount() / 4 * 6;
                Object[] lit = d.lit();
                pass.pushDebugGroup(() -> "Figura GPU avatar");
                pass.setPipeline(RenderSystem.getCompiledPipeline(lit != null ? litPipeline(base) : gpuPipeline(base), pass.activeSubpass()));
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("DynamicTransforms", d.transforms() != null ? d.transforms() : d.renderType().dynamicTransforms());
                for (PreparedRenderType.Texture tex : d.renderType().textures())
                    pass.setUniform(tex.name(), tex.textureView(), tex.sampler());
                pass.setUniform("FiguraParts", d.parts());
                pass.setUniform("FiguraBones", d.bones());
                if (lit != null) {
                    com.mojang.renderpearl.api.textures.GpuSampler smp = (com.mojang.renderpearl.api.textures.GpuSampler) lit[9];
                    Object[] ins = insetFrame();
                    pass.setUniform("ShadowUniforms", (GpuBufferSlice) (ins != null ? ins[0] : lit[0]));
                    for (int i = 0; i < 4; i++) {
                        Object v = ins != null ? ins[1 + i] : null;
                        pass.setUniform("Inset" + i, (com.mojang.renderpearl.api.textures.GpuTextureView)
                                (v instanceof com.mojang.renderpearl.api.textures.GpuTextureView ? v : lit[5]), smp);
                    }
                    pass.setUniform("BlockSolid", (GpuBufferSlice) lit[1]);
                    pass.setUniform("BlockLeaves", (GpuBufferSlice) lit[2]);
                    pass.setUniform("BlockSkyHi", (GpuBufferSlice) lit[3]);
                    pass.setUniform("TerrainDepth", (com.mojang.renderpearl.api.textures.GpuTextureView) lit[5], smp);
                    pass.setUniform("TerrainDepth2", (com.mojang.renderpearl.api.textures.GpuTextureView) lit[6], smp);
                    pass.setUniform("FarDepth", (com.mojang.renderpearl.api.textures.GpuTextureView) lit[7], smp);
                    drewLit = true;
                }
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
}
