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

    private QuasarRenderPasses() {}
}
