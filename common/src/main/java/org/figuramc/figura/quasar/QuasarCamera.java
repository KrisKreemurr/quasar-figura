package org.figuramc.figura.quasar;

import java.util.Locale;

import org.figuramc.figura.avatar.Avatar;
import org.figuramc.figura.math.matrix.FiguraMat4;
import org.figuramc.figura.model.FiguraModelPart;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * quasar-fp-2: your own avatar's eye point for Quasium's first-person camera. An avatar marks it with a part named
 * {@code cam_face} (or {@code QuasarCamera}), usually an empty bone inside the head. After each main-view build of your
 * avatar this keeps where that part's pivot is relative to your feet, in world axes; the camera then sits at your
 * current position plus that offset, so it follows the neck, animations and Pehkui size. Read by Quasium (reflection).
 */
public final class QuasarCamera {
    private static volatile double ox, oy, oz;
    /** quasar-fp-2b: the pivot the head turns around (the cam part's parent, e.g. b_head), same frame */
    private static volatile double hx, hy, hz;
    private static volatile boolean hasPivot;
    private static volatile boolean skinned;
    private static volatile long stamp;
    private static Avatar lookedUpFor;
    private static FiguraModelPart lookedUpRoot;
    private static FiguraModelPart part;
    // fp-diag-1: F3 status
    private static volatile long hostDraws, lastRead;
    private static volatile int searched;
    private static volatile String lastBlock = "no draw of your avatar yet";

    private QuasarCamera() {}

    /** Called at the end of an avatar draw (main view only: extra passes keep their world matrices untouched). */
    public static void afterDraw(Avatar avatar, FiguraModelPart root) {
        if (avatar == null || !avatar.isHost || root == null) return;
        if (QuasarRenderPasses.extraPass) { lastBlock = "only extra-pass draws"; return; }
        hostDraws++;
        if (lookedUpFor != avatar || lookedUpRoot != root) { // a reloaded avatar gets a new part tree
            lookedUpFor = avatar;
            lookedUpRoot = root;
            searched = 0;
            part = find(root);
        }
        if (part == null) { lastBlock = "no part named cam_face (searched " + searched + " parts)"; return; }
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null) return;
        Vec3 feet = p.getPosition(mc.getDeltaTracker().getGameTimeDeltaPartialTick(true));
        double[] w = new double[3];
        // quasar-fp-2c: skinned rigs: place the point the way the skinning places the mesh (the part tree puts it off)
        skinned = org.figuramc.figura.model.SkinnedMesh.skinnedWorldPoint(part, w);
        if (!skinned) {
            FiguraMat4 m = part.savedPartToWorldMat;
            w[0] = m.v14; w[1] = m.v24; w[2] = m.v34;
        }
        ox = w[0] - feet.x;
        oy = w[1] - feet.y;
        oz = w[2] - feet.z;
        FiguraModelPart pivot = part.parent;
        hasPivot = pivot != null;
        if (hasPivot) {
            double[] pw = new double[3];
            if (!org.figuramc.figura.model.SkinnedMesh.skinnedWorldPoint(pivot, pw)) {
                FiguraMat4 pm = pivot.savedPartToWorldMat;
                pw[0] = pm.v14; pw[1] = pm.v24; pw[2] = pm.v34;
            }
            hx = pw[0] - feet.x;
            hy = pw[1] - feet.y;
            hz = pw[2] - feet.z;
        }
        stamp = System.nanoTime();
    }

    private static FiguraModelPart find(FiguraModelPart part) {
        searched++;
        String n = part.name == null ? "" : part.name.toLowerCase(Locale.ROOT);
        if (n.equals("cam_face") || n.equals("quasarcamera")) return part;
        if (part.children != null)
            for (FiguraModelPart c : part.children) {
                FiguraModelPart f = find(c);
                if (f != null) return f;
            }
        return null;
    }

    /**
     * {x, y, z, hx, hy, hz, hasPivot} offsets from your feet to the eye point and to the head pivot (its parent bone),
     * or null when there's none recent (no cam part).
     */
    public static double[] eyeOffset() {
        lastRead = System.nanoTime();
        if (stamp == 0 || System.nanoTime() - stamp > 500_000_000L) return null;
        return new double[] {ox, oy, oz, hx, hy, hz, hasPivot ? 1 : 0};
    }

    /** fp-diag-1: F3 line. */
    public static String f3Line() {
        long now = System.nanoTime();
        String read = lastRead == 0 ? "camera never asked" : now - lastRead < 1_000_000_000L ? "camera reading" : "camera not asking now";
        if (stamp != 0 && now - stamp < 500_000_000L)
            return String.format(Locale.ROOT, "First-person eye: %s at %.2f %.2f %.2f from feet (pivot %s, %s), %s, %d host draws",
                    part == null ? "?" : part.name, ox, oy, oz, hasPivot ? part.parent.name : "none",
                    skinned ? "skinned" : "part tree", read, hostDraws);
        return "First-person eye: none (" + lastBlock + "), " + read + ", " + hostDraws + " host draws";
    }

    /** Forget the cached part (avatar reloaded). */
    public static void reset() {
        lookedUpFor = null;
        lookedUpRoot = null;
        part = null;
        stamp = 0;
    }
}
