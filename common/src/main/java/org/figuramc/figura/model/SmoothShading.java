package org.figuramc.figura.model;

import org.figuramc.figura.math.matrix.FiguraMat4;
import org.figuramc.figura.math.vector.FiguraVec3;
import org.figuramc.figura.math.vector.FiguraVec4;
import org.figuramc.figura.model.rendering.Vertex;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Quasar MC: Blender-style "smooth by angle" and cross-mesh smoothing groups.
 * <p>
 * Each face corner only averages with the faces around it that bend less than the part's smooth angle,
 * so gentle curves go smooth and real edges stay sharp. Meshes that share a smoothing group are smoothed
 * together wherever their vertices meet (e.g. fingers and the hand), compared in the model's rest pose.
 * Runs once after the avatar's model tree is read; the resulting normals are the meshes' own (rest) normals,
 * which skinning then bends with the bones.
 */
public final class SmoothShading {
    private SmoothShading() {}

    /// one face corner in rest-pose model space
    private record Corner(Vertex vertex, FiguraModelPart part, long face, double nx, double ny, double nz, double cos) {}

    public static void apply(FiguraModelPart root) {
        List<FiguraModelPart> parts = new ArrayList<>();
        collect(root, parts);
        if (parts.isEmpty()) return;

        // parts with a group are smoothed together; parts without one on their own
        Map<String, List<FiguraModelPart>> sets = new HashMap<>();
        for (FiguraModelPart p : parts) {
            String key = p.smoothGroup != null ? "g:" + p.smoothGroup : "p:" + System.identityHashCode(p);
            sets.computeIfAbsent(key, k -> new ArrayList<>()).add(p);
        }
        for (List<FiguraModelPart> set : sets.values())
            smoothSet(set);
    }

    private static void collect(FiguraModelPart part, List<FiguraModelPart> out) {
        if (part.smoothAngle >= 0 && part.vertices != null && !part.vertices.isEmpty())
            out.add(part);
        for (FiguraModelPart child : part.children)
            collect(child, out);
    }

    private static void smoothSet(List<FiguraModelPart> set) {
        Map<String, List<Corner>> byPos = new HashMap<>();
        List<Corner> all = new ArrayList<>();
        Map<FiguraModelPart, FiguraMat4> inverses = new HashMap<>();

        long faceBase = 0;
        for (FiguraModelPart part : set) {
            FiguraMat4 rest = restMatrix(part);
            inverses.put(part, rest.inverted());
            double cos = Math.cos(Math.toRadians(Math.min(180, Math.max(0, part.smoothAngle))));

            for (List<Vertex> list : part.vertices.values()) {
                for (int i = 0; i < list.size(); i++) {
                    Vertex v = list.get(i);
                    // faces are stored as 4 corners (triangles repeat their last corner)
                    long face = faceBase + i / 4;
                    FiguraVec3 p = rest.apply(FiguraVec4.of(v.x, v.y, v.z, 1));
                    FiguraVec3 n = rest.apply(FiguraVec4.of(v.nx, v.ny, v.nz, 0));
                    double len = Math.sqrt(n.x * n.x + n.y * n.y + n.z * n.z);
                    if (len < 1e-9) continue;
                    Corner c = new Corner(v, part, face, n.x / len, n.y / len, n.z / len, cos);
                    all.add(c);
                    byPos.computeIfAbsent(key(p), k -> new ArrayList<>(6)).add(c);
                }
                faceBase += (list.size() + 3) / 4 + 1;
            }
        }

        // compute every corner's new normal before writing any (corners read each other's face normals)
        double[] result = new double[all.size() * 3];
        Map<Corner, Integer> index = new HashMap<>();
        for (int i = 0; i < all.size(); i++) index.put(all.get(i), i);

        for (List<Corner> corners : byPos.values()) {
            for (Corner c : corners) {
                double sx = 0, sy = 0, sz = 0;
                List<Long> seen = new ArrayList<>(corners.size());
                for (Corner d : corners) {
                    if (seen.contains(d.face)) continue; // a triangle's repeated corner counts once
                    double dot = c.nx * d.nx + c.ny * d.ny + c.nz * d.nz;
                    if (d != c && dot < c.cos - 1e-6) continue;
                    seen.add(d.face);
                    sx += d.nx; sy += d.ny; sz += d.nz;
                }
                int i = index.get(c) * 3;
                result[i] = sx; result[i + 1] = sy; result[i + 2] = sz;
            }
        }

        for (int i = 0; i < all.size(); i++) {
            Corner c = all.get(i);
            double x = result[i * 3], y = result[i * 3 + 1], z = result[i * 3 + 2];
            double len = Math.sqrt(x * x + y * y + z * z);
            if (len < 1e-9) continue;
            // back into the part's own space
            FiguraVec3 n = inverses.get(c.part).apply(FiguraVec4.of(x / len, y / len, z / len, 0));
            double l2 = Math.sqrt(n.x * n.x + n.y * n.y + n.z * n.z);
            if (l2 < 1e-9) continue;
            c.vertex.nx = (float) (n.x / l2);
            c.vertex.ny = (float) (n.y / l2);
            c.vertex.nz = (float) (n.z / l2);
        }
    }

    /// positions within 1/1000 of a unit count as the same point
    private static String key(FiguraVec3 p) {
        return Math.round(p.x * 1000) + "," + Math.round(p.y * 1000) + "," + Math.round(p.z * 1000);
    }

    /// the part's rest transform from the model root down to (and including) the part
    private static FiguraMat4 restMatrix(FiguraModelPart part) {
        ArrayDeque<FiguraModelPart> chain = new ArrayDeque<>();
        for (FiguraModelPart p = part; p != null; p = p.parent)
            chain.addFirst(p);
        FiguraMat4 m = FiguraMat4.of();
        for (FiguraModelPart p : chain)
            m.rightMultiply(restLocal(p));
        return m;
    }

    private static FiguraMat4 restLocal(FiguraModelPart part) {
        PartCustomization rest = new PartCustomization();
        rest.partType = part.customization.partType;
        rest.setPivot(part.customization.getPivot());
        rest.setRot(part.customization.getRot());
        rest.recalculate();
        return rest.positionMatrix.copy();
    }
}
