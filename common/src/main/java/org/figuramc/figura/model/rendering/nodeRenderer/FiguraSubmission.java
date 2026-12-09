package org.figuramc.figura.model.rendering.nodeRenderer;

import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.FeatureRendererType;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import org.apache.commons.lang3.function.TriFunction;
import org.figuramc.figura.avatar.Avatar;
import org.figuramc.figura.utils.FiguraBufferSource;

/**
 * Quasar MC (26.3): a Figura avatar render request, submitted to Minecraft's feature-render system
 * through NeoForge's {@code submitSpecial} and drawn by {@link FiguraFeatureRenderer}. {@code tint} is Quasium's
 * colored-light tint for the entity at submit time (-1 = none), see {@link org.figuramc.figura.quasar.QuasarTint}.
 */
public record FiguraSubmission(Avatar avatar, EntityRenderState renderState, TriFunction<Avatar, EntityRenderState, FiguraBufferSource, Void> renderer, int tint) implements SubmitNode {
    @Override
    public FeatureRendererType<FiguraSubmission> featureType() {
        return FiguraFeatureRenderer.TYPE;
    }
}
