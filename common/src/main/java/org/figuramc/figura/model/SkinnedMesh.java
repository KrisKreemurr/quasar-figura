package org.figuramc.figura.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import org.figuramc.figura.math.matrix.FiguraMat4;
import org.figuramc.figura.model.rendering.Vertex;
import org.figuramc.figura.parsers.BlockbenchCommonTypes;

import java.util.*;

/**
 * Quasar MC: skinning for meshes inside a Blockbench 5 armature.
 * <p>
 * Bones are regular model parts (groups), so animations, scripts and vanilla parent types move them as usual.
 * Every frame, each bone's skin matrix is its current transform (relative to the armature) times the inverse of its
 * rest transform; a vertex is moved by the weighted blend of the skin matrices of the bones that influence it.
 * This is linear blend skinning, the same as Blockbench's own preview, so meshes bend in-game like in the editor.
 * <p>
 * Meshes set to "Preserve Volume" in the Quasar Blockbench plugin use dual quaternion skinning instead: the bones'
 * rotations are blended (not their matrices), so twisted and bent joints keep their thickness instead of caving in.
 */
public class SkinnedMesh {
    private static final int N = BlockbenchCommonTypes.SKIN_INFLUENCES;

    /// bone index per influence, {@link #N} per source vertex, -1 = unused
    private final int[] boneIdx;
    /// weight per influence, {@link #N} per source vertex
    private final float[] weights;
    private final int sourceCount;
    /// Quasar MC: dual quaternion skinning ("Preserve Volume")
    private boolean dualQuat;

    // bound by bindArmature
    private FiguraModelPart[] bones = new FiguraModelPart[0];
    /// Quasar MC: shared by every mesh of the armature, computes the bones' armature-space skin matrices once per draw
    private Armature armature;
    private FiguraMat4[] skin = new FiguraMat4[0];
    /// Quasar MC: per source vertex, the one bone it follows at full weight (-1 = blended from several)
    private final int[] singleBone;
    /// Quasar MC: the bones this mesh's vertices actually use (a finger piece uses a few of the armature's many)
    private final int[] usedBones;
    /// the mesh part's own rest transform relative to the armature (and its inverse): the vertices are in the
    /// mesh's local space, the skin matrices in armature space, so they are converted in and out with these
    private FiguraMat4 meshRest = FiguraMat4.of(), meshRestInverse = FiguraMat4.of();
    private boolean meshAtOrigin = true;

    // per-frame scratch
    private final FiguraMat4 chain = FiguraMat4.of();
    /// blended 3x4 matrix per source vertex (row major), valid where hasBlend is true
    private final double[] blended;
    private final boolean[] hasBlend;
    private final Map<Integer, List<Vertex>> output = new HashMap<>();

    private SkinnedMesh(int[] boneIdx, float[] weights) {
        this.boneIdx = boneIdx;
        this.weights = weights;
        this.sourceCount = boneIdx.length / N;
        this.blended = new double[sourceCount * 12];
        this.hasBlend = new boolean[sourceCount];
        this.singleBone = new int[sourceCount];
        for (int v = 0; v < sourceCount; v++) {
            int only = -1, used = 0;
            for (int k = 0; k < N; k++) {
                if (weights[v * N + k] > 0f && boneIdx[v * N + k] >= 0) {
                    used++;
                    only = boneIdx[v * N + k];
                }
            }
            singleBone[v] = used == 1 ? only : -1;
        }
        java.util.BitSet usedSet = new java.util.BitSet();
        for (int i = 0; i < boneIdx.length; i++)
            if (boneIdx[i] >= 0 && weights[i] > 0f) usedSet.set(boneIdx[i]);
        this.usedBones = usedSet.stream().toArray();
    }

    // ---- Quasar MC: one bone computation per draw for all meshes of an armature ----
    private static long pass;

    /** Called at the start of every avatar draw (main view, shadow map, GUI...). */
    public static void newPass() {
        pass++;
    }

    /// The bones of one armature: each part on any bone's chain once, parents before children.
    private static final class Armature {
        final FiguraModelPart[] parts;
        final int[] parent;
        final int[] bonePart;
        final FiguraMat4[] restInverse;
        final FiguraMat4[] world;
        final FiguraMat4[] boneSkin;
        long computedPass = -1;
        /** quasar-fp-2c: the armature part itself, for where the armature sits in the world */
        FiguraModelPart armaturePart;

        Armature(FiguraModelPart[] parts, int[] parent, int[] bonePart, FiguraMat4[] restInverse) {
            this.parts = parts;
            this.parent = parent;
            this.bonePart = bonePart;
            this.restInverse = restInverse;
            this.world = new FiguraMat4[parts.length];
            for (int i = 0; i < parts.length; i++) world[i] = FiguraMat4.of();
            this.boneSkin = new FiguraMat4[bonePart.length];
            for (int i = 0; i < bonePart.length; i++) boneSkin[i] = FiguraMat4.of();
        }

        /// world[i] = world[parent] * local(i): the same product the per-bone chains gave, each part multiplied once
        void compute() {
            if (computedPass == pass) return;
            computedPass = pass;
            for (int i = 0; i < parts.length; i++) {
                FiguraMat4 w = world[i];
                if (parent[i] < 0) w.reset();
                else w.set(world[parent[i]]);
                w.rightMultiply(parts[i].customization.positionMatrix);
            }
            for (int b = 0; b < bonePart.length; b++) {
                if (bonePart[b] < 0) continue;
                boneSkin[b].set(world[bonePart[b]]);
                boneSkin[b].rightMultiply(restInverse[b]);
            }
        }
    }

    /// @return skin data for a mesh part, or null if the mesh isn't skinned
    public static SkinnedMesh read(CompoundTag meshData) {
        if (!(meshData.get("ski") instanceof IntArrayTag ski)) return null;
        int[] idx = ski.getAsIntArray();
        ListTag skw = meshData.getListOrEmpty("skw");
        if (idx.length == 0 || idx.length % N != 0 || skw.size() != idx.length) return null;
        float[] w = new float[idx.length];
        for (int i = 0; i < w.length; i++)
            w[i] = skw.getFloatOr(i, 0f);
        SkinnedMesh mesh = new SkinnedMesh(idx, w);
        mesh.dualQuat = meshData.getBooleanOr("sdq", false);
        return mesh;
    }

    /**
     * Called once an armature part and all its children are loaded: links skinned meshes to the bones
     * and stores the bones' rest transforms. Also moves the bones in front of the meshes, so bone transforms
     * are already up to date for the frame when the meshes render.
     */
    public static void bindArmature(FiguraModelPart armature) {
        Map<Integer, FiguraModelPart> boneMap = new HashMap<>();
        List<FiguraModelPart> meshes = new ArrayList<>();
        collect(armature, boneMap, meshes);
        if (meshes.isEmpty()) return;

        int count = 0;
        for (int i : boneMap.keySet()) count = Math.max(count, i + 1);

        FiguraModelPart[] bones = new FiguraModelPart[count];
        FiguraMat4[] restInverse = new FiguraMat4[count];
        // every part on any bone's chain, once, parents before children
        List<FiguraModelPart> parts = new ArrayList<>();
        Map<FiguraModelPart, Integer> partIndex = new IdentityHashMap<>();
        int[] bonePart = new int[count];
        java.util.Arrays.fill(bonePart, -1);
        for (Map.Entry<Integer, FiguraModelPart> e : boneMap.entrySet()) {
            int i = e.getKey();
            FiguraModelPart bone = e.getValue();
            bones[i] = bone;
            FiguraModelPart[] chain = chainFrom(armature, bone);
            for (FiguraModelPart p : chain)
                if (!partIndex.containsKey(p)) {
                    partIndex.put(p, parts.size());
                    parts.add(p);
                }
            bonePart[i] = partIndex.get(bone);

            FiguraMat4 rest = FiguraMat4.of();
            for (FiguraModelPart p : chain)
                rest.rightMultiply(restLocal(p));
            restInverse[i] = rest.inverted();
        }
        int[] parent = new int[parts.size()];
        for (int i = 0; i < parts.size(); i++) {
            FiguraModelPart p = parts.get(i).parent;
            Integer pi = p == null || p == armature ? null : partIndex.get(p);
            parent[i] = pi == null ? -1 : pi; // chains are added root-first, so a parent's index is always lower
        }
        Armature shared = new Armature(parts.toArray(new FiguraModelPart[0]), parent, bonePart, restInverse);
        shared.armaturePart = armature;
        markArmature(armature, shared); // quasar-fp-2c

        for (FiguraModelPart mesh : meshes) {
            SkinnedMesh s = mesh.skin;
            s.bones = bones;
            s.armature = shared;
            // a mesh with its own position/rotation (e.g. a rotated sphere) has vertices in its local space
            FiguraMat4 meshRest = FiguraMat4.of();
            for (FiguraModelPart p : chainFrom(armature, mesh))
                meshRest.rightMultiply(restLocal(p));
            s.meshRest = meshRest;
            s.meshRestInverse = meshRest.inverted();
            s.meshAtOrigin = isIdentity(meshRest);
            s.skin = new FiguraMat4[count];
            for (int i = 0; i < count; i++) s.skin[i] = FiguraMat4.of();
        }

        // bones (and their subtrees) first, so they are rendered (and their matrices recalculated) before the meshes
        armature.children.sort(Comparator.comparingInt(c -> containsBone(c) ? 0 : 1));
    }

    private static void collect(FiguraModelPart part, Map<Integer, FiguraModelPart> bones, List<FiguraModelPart> meshes) {
        for (FiguraModelPart child : part.children) {
            if (child.boneIndex >= 0) bones.put(child.boneIndex, child);
            if (child.skin != null) meshes.add(child);
            collect(child, bones, meshes);
        }
    }

    private static boolean isIdentity(FiguraMat4 m) {
        double e = 1e-9;
        return Math.abs(m.v11 - 1) < e && Math.abs(m.v22 - 1) < e && Math.abs(m.v33 - 1) < e && Math.abs(m.v44 - 1) < e
                && Math.abs(m.v12) < e && Math.abs(m.v13) < e && Math.abs(m.v14) < e
                && Math.abs(m.v21) < e && Math.abs(m.v23) < e && Math.abs(m.v24) < e
                && Math.abs(m.v31) < e && Math.abs(m.v32) < e && Math.abs(m.v34) < e
                && Math.abs(m.v41) < e && Math.abs(m.v42) < e && Math.abs(m.v43) < e;
    }

    private static void markArmature(FiguraModelPart part, Armature a) {
        for (FiguraModelPart child : part.children) {
            child.quasarArmature = a;
            markArmature(child, a);
        }
    }

    /**
     * quasar-fp-2c: where a point fixed to {@code part} (e.g. an empty camera bone in the head) is drawn this frame, the
     * way the skinning draws the mesh around it: the nearest bone's skin matrix (its pose with its rest orientation taken
     * out) applied to the point's rest position, then the armature's world matrix. The plain part tree applies the bones'
     * rest rotations to children again, which puts such points off the visible mesh. World coordinates into
     * {@code out}; false if the part isn't in a skinned armature.
     */
    public static boolean skinnedWorldPoint(FiguraModelPart part, double[] out) {
        if (!(part.quasarArmature instanceof Armature a) || a.armaturePart == null) return false;
        FiguraModelPart bone = part;
        while (bone != null && bone.boneIndex < 0) bone = bone.parent;
        if (bone == null || bone.quasarArmature != a || bone.boneIndex >= a.boneSkin.length || a.bonePart[bone.boneIndex] < 0)
            return false;
        a.compute();
        FiguraMat4 s = a.boneSkin[bone.boneIndex];
        org.figuramc.figura.math.vector.FiguraVec3 p = part.customization.getPivot(); // rest position, armature space
        double x = s.v11 * p.x + s.v12 * p.y + s.v13 * p.z + s.v14;
        double y = s.v21 * p.x + s.v22 * p.y + s.v23 * p.z + s.v24;
        double z = s.v31 * p.x + s.v32 * p.y + s.v33 * p.z + s.v34;
        // armature space -> world: the armature part's saved world matrix is (its matrix) * translate(its pivot)
        org.figuramc.figura.math.vector.FiguraVec3 ap = a.armaturePart.customization.getPivot();
        x -= ap.x; y -= ap.y; z -= ap.z;
        FiguraMat4 w = a.armaturePart.savedPartToWorldMat;
        out[0] = w.v11 * x + w.v12 * y + w.v13 * z + w.v14;
        out[1] = w.v21 * x + w.v22 * y + w.v23 * z + w.v24;
        out[2] = w.v31 * x + w.v32 * y + w.v33 * z + w.v34;
        return true;
    }

    private static boolean containsBone(FiguraModelPart part) {
        if (part.boneIndex >= 0) return true;
        for (FiguraModelPart child : part.children)
            if (containsBone(child)) return true;
        return false;
    }

    /// parts from just below the armature down to (and including) the bone
    private static FiguraModelPart[] chainFrom(FiguraModelPart armature, FiguraModelPart bone) {
        ArrayDeque<FiguraModelPart> chain = new ArrayDeque<>();
        for (FiguraModelPart p = bone; p != null && p != armature; p = p.parent)
            chain.addFirst(p);
        return chain.toArray(new FiguraModelPart[0]);
    }

    /// a part's local transform in its rest pose (only its pivot and load-time rotation)
    private static FiguraMat4 restLocal(FiguraModelPart part) {
        PartCustomization rest = new PartCustomization();
        rest.partType = part.customization.partType;
        rest.setPivot(part.customization.getPivot());
        rest.setRot(part.customization.getRot());
        rest.recalculate();
        return rest.positionMatrix.copy();
    }

    /**
     * @param source the mesh's own (rest pose) vertices, by texture
     * @return vertices moved by the bones; the returned lists are reused every frame
     */
    public Map<Integer, List<Vertex>> deform(Map<Integer, List<Vertex>> source) {
        // 1. skin matrix of every bone for this frame
        if (armature == null) return source;
        armature.compute();
        for (int b : usedBones) {
            if (b >= bones.length || bones[b] == null) continue;
            skin[b].set(armature.boneSkin[b]);
            // armature space -> the mesh's local space: meshRest^-1 * skin * meshRest
            if (!meshAtOrigin) {
                skin[b].multiply(meshRestInverse);
                skin[b].rightMultiply(meshRest);
            }
        }

        // Quasar MC: the same pose as the last deform (a second draw in the same frame, e.g. the player shadow map,
        // or a pose that didn't change between frames): the moved vertices are still in `output`, reuse them
        if (sameAsLast(source)) {
            org.figuramc.figura.quasar.FiguraTimings.countSkin(true, sourceCount);
            return output;
        }
        org.figuramc.figura.quasar.FiguraTimings.countSkin(false, sourceCount);

        // 2. blend the skin matrices per source vertex
        if (dualQuat) blendDualQuaternions();
        else for (int v = 0; v < sourceCount; v++) {
            int o = v * 12;
            if (copySingle(v, o)) continue;
            double total = 0;
            for (int k = 0; k < 12; k++) blended[o + k] = 0;
            for (int k = 0; k < N; k++) {
                int b = boneIdx[v * N + k];
                float w = weights[v * N + k];
                if (b < 0 || b >= bones.length || bones[b] == null || w <= 0f) continue;
                FiguraMat4 m = skin[b];
                blended[o] += w * m.v11; blended[o + 1] += w * m.v12; blended[o + 2] += w * m.v13; blended[o + 3] += w * m.v14;
                blended[o + 4] += w * m.v21; blended[o + 5] += w * m.v22; blended[o + 6] += w * m.v23; blended[o + 7] += w * m.v24;
                blended[o + 8] += w * m.v31; blended[o + 9] += w * m.v32; blended[o + 10] += w * m.v33; blended[o + 11] += w * m.v34;
                total += w;
            }
            hasBlend[v] = total > 0;
            // renormalize if some influencing bone was not exported
            if (hasBlend[v] && Math.abs(total - 1) > 1e-6)
                for (int k = 0; k < 12; k++) blended[o + k] /= total;
        }

        // 3. move the vertices
        for (Map.Entry<Integer, List<Vertex>> entry : source.entrySet()) {
            List<Vertex> src = entry.getValue();
            List<Vertex> dst = output.get(entry.getKey());
            if (dst == null || dst.size() != src.size()) {
                dst = new ArrayList<>(src.size());
                for (Vertex vertex : src) dst.add(vertex.copy());
                output.put(entry.getKey(), dst);
            }
            for (int i = 0; i < src.size(); i++) {
                Vertex s = src.get(i), d = dst.get(i);
                d.u = s.u; d.v = s.v;
                int v = s.sourceIndex;
                if (v < 0 || v >= sourceCount || !hasBlend[v]) {
                    d.x = s.x; d.y = s.y; d.z = s.z;
                    d.nx = s.nx; d.ny = s.ny; d.nz = s.nz;
                    continue;
                }
                int o = v * 12;
                double x = s.x, y = s.y, z = s.z;
                d.x = (float) (blended[o] * x + blended[o + 1] * y + blended[o + 2] * z + blended[o + 3]);
                d.y = (float) (blended[o + 4] * x + blended[o + 5] * y + blended[o + 6] * z + blended[o + 7]);
                d.z = (float) (blended[o + 8] * x + blended[o + 9] * y + blended[o + 10] * z + blended[o + 11]);

                double nx = s.nx, ny = s.ny, nz = s.nz;
                double tx = blended[o] * nx + blended[o + 1] * ny + blended[o + 2] * nz;
                double ty = blended[o + 4] * nx + blended[o + 5] * ny + blended[o + 6] * nz;
                double tz = blended[o + 8] * nx + blended[o + 9] * ny + blended[o + 10] * nz;
                double len = Math.sqrt(tx * tx + ty * ty + tz * tz);
                if (len > 1e-9) {
                    d.nx = (float) (tx / len); d.ny = (float) (ty / len); d.nz = (float) (tz / len);
                } else {
                    d.nx = s.nx; d.ny = s.ny; d.nz = s.nz;
                }
            }
        }
        // drop lists for textures the mesh no longer has
        if (output.size() != source.size())
            output.keySet().retainAll(source.keySet());
        lastSource = source;
        lastDualQuat = dualQuat;
        return output;
    }

    /// a vertex that follows one bone fully takes that bone's matrix as is (no blending; same result either way)
    private boolean copySingle(int v, int o) {
        int b = singleBone[v];
        if (b < 0 || b >= bones.length || bones[b] == null) return false;
        FiguraMat4 m = skin[b];
        blended[o] = m.v11; blended[o + 1] = m.v12; blended[o + 2] = m.v13; blended[o + 3] = m.v14;
        blended[o + 4] = m.v21; blended[o + 5] = m.v22; blended[o + 6] = m.v23; blended[o + 7] = m.v24;
        blended[o + 8] = m.v31; blended[o + 9] = m.v32; blended[o + 10] = m.v33; blended[o + 11] = m.v34;
        hasBlend[v] = true;
        return true;
    }

    // ---- Quasar MC: reuse the last deform when the pose is unchanged ----
    /// the 12 meaningful values of every bone's skin matrix at the last full deform
    private double[] lastSkin = new double[0];
    private Map<Integer, List<Vertex>> lastSource;
    private boolean lastDualQuat;

    /// true if this deform's skin matrices equal the last full deform's; records them otherwise
    private boolean sameAsLast(Map<Integer, List<Vertex>> source) {
        int n = skin.length * 12;
        boolean same = lastSource == source && lastDualQuat == dualQuat && lastSkin.length == n && !output.isEmpty();
        if (lastSkin.length != n) lastSkin = new double[n];
        for (int b : usedBones) {
            if (b >= skin.length) continue;
            FiguraMat4 m = skin[b];
            int o = b * 12;
            if (m == null || bones[b] == null) continue;
            double[] l = lastSkin;
            if (l[o] != m.v11 || l[o + 1] != m.v12 || l[o + 2] != m.v13 || l[o + 3] != m.v14
                    || l[o + 4] != m.v21 || l[o + 5] != m.v22 || l[o + 6] != m.v23 || l[o + 7] != m.v24
                    || l[o + 8] != m.v31 || l[o + 9] != m.v32 || l[o + 10] != m.v33 || l[o + 11] != m.v34) {
                same = false;
                l[o] = m.v11; l[o + 1] = m.v12; l[o + 2] = m.v13; l[o + 3] = m.v14;
                l[o + 4] = m.v21; l[o + 5] = m.v22; l[o + 6] = m.v23; l[o + 7] = m.v24;
                l[o + 8] = m.v31; l[o + 9] = m.v32; l[o + 10] = m.v33; l[o + 11] = m.v34;
            }
        }
        if (!same) lastSource = null; // a full deform follows and sets it again
        return same;
    }
    // ---- Quasar MC: dual quaternion skinning ----

    /// per bone: rotation quaternion (x, y, z, w), dual part (x, y, z, w), and scale (x, y, z)
    private double[] boneDq = new double[0];

    /// fills {@link #blended}/{@link #hasBlend} like the linear path, but from blended dual quaternions
    private void blendDualQuaternions() {
        int count = bones.length;
        if (boneDq.length != count * 11) boneDq = new double[count * 11];
        for (int b : usedBones) {
            if (b >= count || bones[b] == null) continue;
            toDualQuaternion(skin[b], boneDq, b * 11);
        }

        for (int v = 0; v < sourceCount; v++) {
            if (copySingle(v, v * 12)) continue;
            double rx = 0, ry = 0, rz = 0, rw = 0, dx = 0, dy = 0, dz = 0, dw = 0, sx = 0, sy = 0, sz = 0, total = 0;
            int first = -1;
            for (int k = 0; k < N; k++) {
                int b = boneIdx[v * N + k];
                float w = weights[v * N + k];
                if (b < 0 || b >= count || bones[b] == null || w <= 0f) continue;
                int q = b * 11;
                if (first < 0) first = q;
                // keep every rotation on the same side as the first one, so blends take the short way around
                double dot = boneDq[q] * boneDq[first] + boneDq[q + 1] * boneDq[first + 1]
                        + boneDq[q + 2] * boneDq[first + 2] + boneDq[q + 3] * boneDq[first + 3];
                double ws = dot < 0 ? -w : w;
                rx += ws * boneDq[q]; ry += ws * boneDq[q + 1]; rz += ws * boneDq[q + 2]; rw += ws * boneDq[q + 3];
                dx += ws * boneDq[q + 4]; dy += ws * boneDq[q + 5]; dz += ws * boneDq[q + 6]; dw += ws * boneDq[q + 7];
                sx += w * boneDq[q + 8]; sy += w * boneDq[q + 9]; sz += w * boneDq[q + 10];
                total += w;
            }
            double len = Math.sqrt(rx * rx + ry * ry + rz * rz + rw * rw);
            hasBlend[v] = total > 0 && len > 1e-12;
            if (!hasBlend[v]) continue;
            rx /= len; ry /= len; rz /= len; rw /= len;
            dx /= len; dy /= len; dz /= len; dw /= len;
            sx /= total; sy /= total; sz /= total;

            // translation = 2 * dual * conjugate(real)
            double tx = 2 * (-dw * rx + dx * rw - dy * rz + dz * ry);
            double ty = 2 * (-dw * ry + dy * rw - dz * rx + dx * rz);
            double tz = 2 * (-dw * rz + dz * rw - dx * ry + dy * rx);

            // rotation matrix, times the blended scale (applied before the rotation, like in the skin matrices)
            int o = v * 12;
            blended[o] = (1 - 2 * (ry * ry + rz * rz)) * sx;
            blended[o + 1] = 2 * (rx * ry - rz * rw) * sy;
            blended[o + 2] = 2 * (rx * rz + ry * rw) * sz;
            blended[o + 3] = tx;
            blended[o + 4] = 2 * (rx * ry + rz * rw) * sx;
            blended[o + 5] = (1 - 2 * (rx * rx + rz * rz)) * sy;
            blended[o + 6] = 2 * (ry * rz - rx * rw) * sz;
            blended[o + 7] = ty;
            blended[o + 8] = 2 * (rx * rz - ry * rw) * sx;
            blended[o + 9] = 2 * (ry * rz + rx * rw) * sy;
            blended[o + 10] = (1 - 2 * (rx * rx + ry * ry)) * sz;
            blended[o + 11] = tz;
        }
    }

    /// splits a skin matrix into rotation + translation (as a unit dual quaternion) and per-axis scale
    public static void toDualQuaternion(FiguraMat4 m, double[] out, int o) {
        double sx = Math.sqrt(m.v11 * m.v11 + m.v21 * m.v21 + m.v31 * m.v31);
        double sy = Math.sqrt(m.v12 * m.v12 + m.v22 * m.v22 + m.v32 * m.v32);
        double sz = Math.sqrt(m.v13 * m.v13 + m.v23 * m.v23 + m.v33 * m.v33);
        if (sx < 1e-12) sx = 1;
        if (sy < 1e-12) sy = 1;
        if (sz < 1e-12) sz = 1;
        double m00 = m.v11 / sx, m01 = m.v12 / sy, m02 = m.v13 / sz;
        double m10 = m.v21 / sx, m11 = m.v22 / sy, m12 = m.v23 / sz;
        double m20 = m.v31 / sx, m21 = m.v32 / sy, m22 = m.v33 / sz;

        double qx, qy, qz, qw;
        double trace = m00 + m11 + m22;
        if (trace > 0) {
            double s = 0.5 / Math.sqrt(trace + 1);
            qw = 0.25 / s; qx = (m21 - m12) * s; qy = (m02 - m20) * s; qz = (m10 - m01) * s;
        } else if (m00 > m11 && m00 > m22) {
            double s = 2 * Math.sqrt(1 + m00 - m11 - m22);
            qw = (m21 - m12) / s; qx = 0.25 * s; qy = (m01 + m10) / s; qz = (m02 + m20) / s;
        } else if (m11 > m22) {
            double s = 2 * Math.sqrt(1 + m11 - m00 - m22);
            qw = (m02 - m20) / s; qx = (m01 + m10) / s; qy = 0.25 * s; qz = (m12 + m21) / s;
        } else {
            double s = 2 * Math.sqrt(1 + m22 - m00 - m11);
            qw = (m10 - m01) / s; qx = (m02 + m20) / s; qy = (m12 + m21) / s; qz = 0.25 * s;
        }
        double ql = Math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw);
        qx /= ql; qy /= ql; qz /= ql; qw /= ql;

        double tx = m.v14, ty = m.v24, tz = m.v34;
        // dual = 0.5 * (t, 0) * real
        out[o] = qx; out[o + 1] = qy; out[o + 2] = qz; out[o + 3] = qw;
        out[o + 4] = 0.5 * (tx * qw + ty * qz - tz * qy);
        out[o + 5] = 0.5 * (-tx * qz + ty * qw + tz * qx);
        out[o + 6] = 0.5 * (tx * qy - ty * qx + tz * qw);
        out[o + 7] = 0.5 * (-tx * qx - ty * qy - tz * qz);
        out[o + 8] = sx; out[o + 9] = sy; out[o + 10] = sz;
    }

    // ---- Quasar MC gpu-skin-1: what the GPU avatar path needs to bend this mesh in the vertex shader ----

    /** Bound to an armature and drawable on the GPU (dual quaternion meshes only when they sit at the armature's origin). */
    public boolean gpuReady() {
        return armature != null && (!dualQuat || meshAtOrigin);
    }

    /** The shared armature this mesh is bound to (one bone table per armature). */
    public Object gpuArmature() { return armature; }

    /** Number of bone slots of the armature (bone indices run 0..count-1). */
    public int gpuBoneCount() { return bones.length; }

    /** Computes the armature's skin matrices for this draw (once per draw for all its meshes) and returns them. */
    public FiguraMat4[] gpuBoneSkins() {
        armature.compute();
        return armature.boneSkin;
    }

    /** Whether bone {@code b} exists (bones missing from the export keep a zero weight). */
    public boolean gpuBoneValid(int b) {
        return b >= 0 && b < bones.length && bones[b] != null && armature.bonePart[b] >= 0;
    }

    public boolean gpuDualQuat() { return dualQuat; }
    public boolean gpuAtOrigin() { return meshAtOrigin; }
    public FiguraMat4 gpuMeshRest() { return meshRest; }
    public FiguraMat4 gpuMeshRestInverse() { return meshRestInverse; }
    public int gpuSourceCount() { return sourceCount; }

    /** Influence {@code k} of source vertex {@code v}: bone index (-1 = none) and weight. */
    public int gpuBone(int v, int k) { return boneIdx[v * N + k]; }
    public float gpuWeight(int v, int k) { return weights[v * N + k]; }
}
