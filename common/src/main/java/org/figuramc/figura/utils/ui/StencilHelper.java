package org.figuramc.figura.utils.ui;

import com.mojang.renderpearl.backend.opengl.GlStateManager;
import org.lwjgl.opengl.GL11;

// not used atm so i won't bother porting it lol

public class StencilHelper {
    // -- Variables -- //
    public int stencilLayerID = 1;

    // -- Functions -- // 

    /**
     * Sets the current rendering state to draw to this card's stencil ID.
     *
     * Every pixel drawn in this rendering mode is set to the stencil layer ID.
     */
  /*  public void setupStencilWrite() {
        // Allow writing to stencil buffer
        {} // 26.4: GL state is per device and the pack runs on Vulkan

        // Stencil fail = keep (never happens)
        // Depth fail = keep
        // Both success = replace with layer ID
        {} // 26.4: GL state is per device and the pack runs on Vulkan

        // Always write the stencil ID for drawing prep phase.
        {} // 26.4: GL state is per device and the pack runs on Vulkan
    }

    /**
     * Sets the current rendering state to test all geometry against this card's stencil ID.
     *
     * If the pixel at a given location doesn't match the stencil ID, the pixel does not draw.
     /
    public void setupStencilTest() {
        // Turn off writing to stecil buffer, we're only testing against it here.
        {} // 26.4: GL state is per device and the pack runs on Vulkan
        {} // 26.4: GL state is per device and the pack runs on Vulkan

        // Test against the stencil layer ID.
        {} // 26.4: GL state is per device and the pack runs on Vulkan
    }

    /**
     * Turns "off" stencil testing without actually disabling it.
     /
    public void resetStencilState() {
        // Turn off writing to stecil buffer.
        {} // 26.4: GL state is per device and the pack runs on Vulkan
        {} // 26.4: GL state is per device and the pack runs on Vulkan

        // Always succeed in the stencil test, no matter what.
        {} // 26.4: GL state is per device and the pack runs on Vulkan
    }*/
}
