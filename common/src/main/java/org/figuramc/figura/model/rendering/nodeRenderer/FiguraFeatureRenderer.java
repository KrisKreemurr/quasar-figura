package org.figuramc.figura.model.rendering.nodeRenderer;

import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRendererType;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.figuramc.figura.utils.FiguraBufferSource;

import java.util.List;

/**
 * Quasar MC (26.3): draws Figura avatars inside Minecraft's feature-render system.
 * Registered through NeoForge's RegisterFeatureRenderersEvent. Figura's renderer asks for a
 * VertexConsumer per RenderType; we hand it the feature system's vertex builders.
 */
public class FiguraFeatureRenderer extends RenderTypeFeatureRenderer<FiguraSubmission> {
    public static final FeatureRendererType<FiguraSubmission> TYPE = FeatureRendererType.create("figura_avatar");

    /// Quasar MC: GPU avatar draws per group (index = group index), see GpuAvatars
    private final java.util.List<java.util.List<org.figuramc.figura.quasar.GpuAvatars.Draw>> gpuDraws = new java.util.ArrayList<>();
    /// Quasar MC: reused avatar builds drawn from GPU copies, per group (see AvatarRate)
    private final java.util.List<java.util.List<org.figuramc.figura.quasar.AvatarRate.GpuDraw>> reuseDraws = new java.util.ArrayList<>();

    @Override
    protected void buildGroup(FeatureFrameContext context, List<FiguraSubmission> submissions) {
        java.util.List<org.figuramc.figura.quasar.GpuAvatars.Draw> draws = new java.util.ArrayList<>();
        gpuDraws.add(draws);
        java.util.List<org.figuramc.figura.quasar.AvatarRate.GpuDraw> reuse = new java.util.ArrayList<>();
        reuseDraws.add(reuse);
        org.figuramc.figura.quasar.GpuAvatars.currentDraws = draws;
        org.figuramc.figura.quasar.AvatarRate.currentDraws = reuse;
        try {
            buildGroupInner(submissions);
        } finally {
            org.figuramc.figura.quasar.GpuAvatars.currentDraws = null;
            org.figuramc.figura.quasar.AvatarRate.currentDraws = null;
        }
    }

    @Override
    public void executeGroup(FeatureFrameContext context, net.minecraft.client.renderer.oit.OitStage stage,
                             com.mojang.renderpearl.api.commands.RenderPass renderPass, int groupIndex, List<FiguraSubmission> submits, boolean strictlyOrdered) {
        super.executeGroup(context, stage, renderPass, groupIndex, submits, strictlyOrdered);
        if (stage == null && groupIndex < gpuDraws.size())
            org.figuramc.figura.quasar.GpuAvatars.execute(renderPass, gpuDraws.get(groupIndex));
        if (stage == null && groupIndex < reuseDraws.size())
            org.figuramc.figura.quasar.AvatarRate.execute(renderPass, reuseDraws.get(groupIndex));
    }

    @Override
    public void finishExecute(FeatureFrameContext context) {
        super.finishExecute(context);
        gpuDraws.clear();
        reuseDraws.clear();
    }

    private void buildGroupInner(List<FiguraSubmission> submissions) {
        FiguraBufferSource bufferSource = this::getVertexBuilder;
        for (FiguraSubmission submission : submissions) {
            if (submission.avatar() == null)
                continue;
            org.figuramc.figura.quasar.QuasarTint.active = submission.tint();
            try {
                submission.renderer().apply(submission.avatar(), submission.renderState(), bufferSource);
            } finally {
                org.figuramc.figura.quasar.QuasarTint.active = -1;
            }
        }
    }
}
