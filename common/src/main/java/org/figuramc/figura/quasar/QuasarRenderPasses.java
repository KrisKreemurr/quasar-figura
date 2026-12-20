package org.figuramc.figura.quasar;

/**
 * Quasar MC: extra draws of the same frame (Quasium's player shadow map and shadow data passes; later mirrors).
 *
 * <p>While {@link #extraPass} is set, avatars are drawn in the pose the main render already computed this frame and
 * their RENDER / POST_RENDER script events are <b>not</b> run. Scripts that step physics per render event (jiggle
 * physics) would otherwise advance once per extra draw: two shadow passes made them run three times a frame, which
 * made them stiff and springy.</p>
 *
 * <p>Set by other mods through reflection ({@code getField("extraPass")}), so neither depends on the other.</p>
 */
public final class QuasarRenderPasses {
    public static volatile boolean extraPass;

    /**
     * Set with {@link #extraPass} by Quasar Portals while a portal or mirror view builds its entities: the avatar gets
     * its own reused build there (seen in third person, head included), apart from the shadow pass's.
     */
    public static volatile boolean portalPass;

    /**
     * Set with {@link #extraPass} by Quasium's character shadows (its player-data and per-player shadow passes): the
     * avatar is drawn from the main view's own reused build, the exact pose on screen, so a body's shadow on itself
     * lines up with what is drawn. Still no script events.
     */
    public static volatile boolean mainPose;

    /**
     * quasar-fp-1: set by Quasium while its own first person draws your body in the world (the FirstPerson mod's
     * separate headless build isn't used). Your first-person build is then the same full build as third person (the head
     * is hidden per pixel on the GPU), so the shadow passes may replay it: one build for body and shadow.
     */
    public static volatile boolean firstPersonBody;

    /**
     * quasar-ghost-1: set by Quasar Unbound to "is this entity id a ghost". Ghosts always use the pack's ghost look
     * (the vanilla model drawn see-through and glowing), so their Figura avatar isn't drawn while they're ghosts.
     */
    public static volatile java.util.function.IntPredicate quasarGhost;

    public static boolean isGhost(int entityId) {
        java.util.function.IntPredicate p = quasarGhost;
        return p != null && p.test(entityId);
    }

    private QuasarRenderPasses() {}
}
