package org.figuramc.figura.quasar;

import java.lang.reflect.Field;

/**
 * Quasar MC: colored light on Figura avatars.
 *
 * <p>Quasium tints entity models by the color of nearby block light (EntityTint), but only while Minecraft's own
 * models are submitted. Figura avatars are queued during the entity's submit and drawn later by
 * FiguraFeatureRenderer, so their parts never got the tint. The tint is read from Quasium when the avatar is
 * queued ({@link #capture()}), kept on the submission, and applied to the avatar's vertex colors while it draws
 * ({@link #active}). Read by reflection so Figura still runs without Quasium.</p>
 */
public final class QuasarTint {
    private static final Field CURRENT;

    static {
        Field f = null;
        try {
            Class<?> c = Class.forName("io.github.kriskreemurr.quasarmc.quasium.light.EntityTint", false,
                    QuasarTint.class.getClassLoader());
            f = c.getField("current");
        } catch (Throwable ignored) {
            // Quasium not installed
        }
        CURRENT = f;
    }

    /** ARGB tint of the avatar being drawn right now (render thread), -1 = none. */
    public static int active = -1;

    private QuasarTint() {}

    /** Quasium's tint for the entity being submitted right now, -1 if none. */
    public static int capture() {
        if (CURRENT == null) return -1;
        try {
            return CURRENT.getInt(null);
        } catch (Throwable t) {
            return -1;
        }
    }
}
