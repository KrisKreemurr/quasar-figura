package org.figuramc.figura.model.rendering;

import net.minecraft.util.LightCoordsUtil;

import org.figuramc.figura.utils.FiguraBufferSource;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.datafixers.util.Pair;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import org.figuramc.figura.FiguraMod;
import org.figuramc.figura.avatar.Avatar;
import org.figuramc.figura.config.Configs;
import org.figuramc.figura.lua.api.ClientAPI;
import org.figuramc.figura.math.matrix.FiguraMat3;
import org.figuramc.figura.math.matrix.FiguraMat4;
import org.figuramc.figura.math.vector.FiguraVec3;
import org.figuramc.figura.math.vector.FiguraVec4;
import org.figuramc.figura.model.*;
import org.figuramc.figura.model.rendering.texture.FiguraRenderTypes;
import org.figuramc.figura.model.rendering.texture.FiguraTexture;
import org.figuramc.figura.model.rendering.texture.FiguraTextureSet;
import org.figuramc.figura.model.rendertasks.RenderTask;
import org.figuramc.figura.utils.ColorUtils;
import org.figuramc.figura.utils.ui.UIHelper;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

public class ImmediateFiguraRenderer extends FiguraRenderer {

    protected final PartCustomization.PartCustomizationStack customizationStack = new PartCustomization.PartCustomizationStack();

    public static final FiguraMat4 CAMERA_POS_TO_WORLD_MATRIX = FiguraMat4.of();

    private static final PartCustomization pivotOffsetter = new PartCustomization();
    protected static final VertexBuffer VERTEX_BUFFER = new VertexBuffer();

    /// Quasar MC: the part / texture index being pushed (set by FiguraModelPart), for GPU avatars
    /** Quasar MC avatar-rate-1: this avatar's recorded build (see AvatarRate) */
    public final org.figuramc.figura.quasar.AvatarRate.Cache quasarRateCache = new org.figuramc.figura.quasar.AvatarRate.Cache();
    /** extra passes (player shadow map) record their own build: in first person the main view hides the head, the shadow must not */
    public final org.figuramc.figura.quasar.AvatarRate.Cache quasarRateCacheExtra = new org.figuramc.figura.quasar.AvatarRate.Cache();
    /** Quasar MC: portal and mirror views (third person, head included) */
    public final org.figuramc.figura.quasar.AvatarRate.Cache quasarRateCachePortal = new org.figuramc.figura.quasar.AvatarRate.Cache();
    public org.figuramc.figura.model.FiguraModelPart quasarGpuPart;
    /** cpu-parts-diag-1: the part being pushed, for the F3 list of parts that fell back to the CPU path */
    public String quasarPartName;
    public int quasarGpuTexture = -1;
    /// Quasar MC gpu-skin-1: the part being pushed is a skinned mesh handed over unbent (GPU bends it); null = rigid or CPU-bent
    public org.figuramc.figura.model.SkinnedMesh quasarGpuSkin;
    /// its unbent vertices by texture, to bend on the CPU after all if a layer can't go to the GPU
    public java.util.Map<Integer, List<Vertex>> quasarGpuSkinSource;
    private boolean quasarGpuPass;

    /** Quasar MC: this avatar draw sends eligible parts to the GPU (see GpuAvatars). */
    public boolean quasarGpuPass() { return quasarGpuPass; }

    public ImmediateFiguraRenderer(Avatar avatar) {
        super(avatar);

        // Vertex data, read model parts
        root = FiguraModelPartReader.read(avatar, avatar.nbt.getCompoundOrEmpty("models"), textureSets, false);

        sortParts();
    }

    public void checkEmpty() {
        if (!customizationStack.isEmpty())
            throw new IllegalStateException("Customization stack not empty!");
    }

    @Override
    public int render() {
        return commonRender(1.5d);
    }

    @Override
    public int renderSpecialParts() {
        return commonRender(0);
    }

    @Override
    public void updateMatrices() {
        // flag rendering state
        this.isRendering = true;

        // setup root customizations
        PartCustomization customization = setupRootCustomization(1.5d);

        // Push transform
        customizationStack.push(customization);

        // world matrices
        CAMERA_POS_TO_WORLD_MATRIX.set(FiguraRenderer.worldToCameraPosMatrix().invert());

        // calculate each part matrices (Quasar MC: pooled stack entries, nothing escapes this walk)
        customizationStack.pooled = true;
        try {
            calculatePartMatrices(root);
        } finally {
            customizationStack.pooled = false;
        }

        // finish rendering
        customizationStack.pop();
        checkEmpty();

        this.isRendering = false;
    }

    public int getComplexity() {
        // complexity
        int prev = avatar.complexity.remaining;
        int[] remainingComplexity = new int[] {prev};

        // explore all model parts
        if (root.customization.visible) {
            if (currentFilterScheme.parentType.isSeparate) {
                List<FiguraModelPart> parts = separatedParts.get(currentFilterScheme.parentType);
                if (parts != null) {
                    for (FiguraModelPart part : parts) {
                        if (currentFilterScheme.parentType == ParentType.Item && part != itemToRender)
                            continue;

                        getPartComplexity(part, remainingComplexity, currentFilterScheme.initialValue);
                    }
                }
            } else {
                getPartComplexity(root, remainingComplexity, currentFilterScheme.initialValue);
            }
        }
        return prev - Math.max(remainingComplexity[0], 0);
    }

    protected int commonRender(double vertOffset) {
        // Quasar MC: GPU avatar parts (recorded builds keep their GPU half too, see AvatarRate.Cache.setGpu)
        quasarGpuPass = org.figuramc.figura.quasar.GpuAvatars.active();
        if (quasarGpuPass) org.figuramc.figura.quasar.GpuAvatars.beginPass(avatar);
        org.figuramc.figura.model.SkinnedMesh.newPass(); // Quasar MC: bone matrices once per draw, shared by all meshes
        // flag rendering state
        this.isRendering = true;

        // iris fix
        int irisConfig = UIHelper.paperdoll || !ClientAPI.hasShaderPackMod() ? 0 : Configs.IRIS_COMPATIBILITY_FIX.value;
        doIrisEmissiveFix = (irisConfig >= 2 && ClientAPI.hasShaderPack()) || (avatar.renderMode != EntityRenderMode.RENDER && avatar.renderMode != EntityRenderMode.WORLD);
        offsetRenderLayers = irisConfig >= 1;

        // custom textures
        for (FiguraTextureSet set : textureSets)
            set.uploadIfNeeded();
        for (FiguraTexture texture : customTextures.values())
            texture.uploadIfDirty(false, false);

        // Set shouldRenderPivots
        int config = Configs.RENDER_DEBUG_PARTS_PIVOT.value;
        if (!Minecraft.getInstance().debugEntries.isCurrentlyEnabled(DebugScreenEntries.ENTITY_HITBOXES) || (!avatar.isHost && config < 2))
            shouldRenderPivots = 0;
        else
            shouldRenderPivots = config;
        // Quasar MC: pivot boxes and separate-part draws aren't reproduced by a recorded build
        if (shouldRenderPivots != 0 || currentFilterScheme.parentType.isSeparate)
            org.figuramc.figura.quasar.AvatarRate.invalidateRecording();

        // world matrices
        if (allowMatrixUpdate) {
            CAMERA_POS_TO_WORLD_MATRIX.set(FiguraRenderer.worldToCameraPosMatrix().invert());
        }

        // complexity
        int prev = avatar.complexity.remaining;
        int[] remainingComplexity = new int[] {prev};

        // render all model parts
        if (root.customization.visible) {
            if (currentFilterScheme.parentType.isSeparate) {
                List<FiguraModelPart> parts = separatedParts.get(currentFilterScheme.parentType);
                if (parts != null) {
                    boolean renderLayer = !currentFilterScheme.parentType.isRenderLayer;
                    if (renderLayer) {
                        PartCustomization customization = setupRootCustomization(vertOffset);
                        customizationStack.push(customization); // push root
                        customizationStack.push(root.customization); // push "models"
                    }

                    for (FiguraModelPart part : parts) {
                        if (currentFilterScheme.parentType == ParentType.Item && part != itemToRender)
                            continue;

                        boolean saved = part.savedCustomization != null;
                        if (saved) {
                            customizationStack.push(part.savedCustomization);
                            part.savedCustomization = null;
                        }

                        renderPart(part, remainingComplexity, currentFilterScheme.initialValue);

                        if (saved) customizationStack.pop();
                    }

                    if (renderLayer) {
                        customizationStack.pop(); // pop "models"
                        customizationStack.pop(); // pop root
                    }
                }
            } else {
                PartCustomization customization = setupRootCustomization(vertOffset);
                customizationStack.push(customization);
                renderPart(root, remainingComplexity, currentFilterScheme.initialValue);
                customizationStack.pop();
            }

            // push vertices to vertex consumer
            long qd = org.figuramc.figura.quasar.FiguraTimings.start();
            FiguraMod.pushProfiler("draw");
            FiguraMod.pushProfiler("primary");
            VERTEX_BUFFER.consume(true, bufferSource);
            FiguraMod.popPushProfiler("secondary");
            VERTEX_BUFFER.consume(false, bufferSource);
            FiguraMod.popProfiler(2);
            if (quasarGpuPass) org.figuramc.figura.quasar.GpuAvatars.endPass(avatar);
            org.figuramc.figura.quasar.QuasarCamera.afterDraw(avatar, root); // quasar-fp-2

            if (bufferSource instanceof FiguraBufferSource bs) {
                bs.endLastBatch();
            }
            org.figuramc.figura.quasar.FiguraTimings.stopModel(org.figuramc.figura.quasar.FiguraTimings.ModelPart.SUBMIT, qd);

            // finish rendering
            checkEmpty();
        }

        this.isRendering = false;
        if (this.dirty)
            clean();

        return prev - Math.max(remainingComplexity[0], 0);
    }

    protected PartCustomization setupRootCustomization(double vertOffset) {
        PartCustomization customization = new PartCustomization();

        customization.setPrimaryRenderType(FiguraRenderTypes.TRANSLUCENT);
        customization.setSecondaryRenderType(FiguraRenderTypes.EMISSIVE);

        double s = 1.0 / 16;
        customization.positionMatrix.scale(s, s, s);
        customization.positionMatrix.rotateZ(180);
        customization.positionMatrix.translate(0, vertOffset, 0);
        customization.normalMatrix.rotateZ(180);

        customization.positionMatrix.multiply(posMat);
        customization.normalMatrix.multiply(normalMat);

        customization.light = light;
        customization.alpha = alpha;
        customization.overlay = overlay;

        customization.primaryTexture = new TextureCustomization(FiguraTextureSet.OverrideType.PRIMARY, null);
        customization.secondaryTexture = new TextureCustomization(FiguraTextureSet.OverrideType.SECONDARY, null);

        return customization;
    }

    // Quasar MC: last part-light lookup (see renderPart)
    private Level quasarLightLevel;
    private int quasarLightX, quasarLightY, quasarLightZ, quasarLight;

    protected boolean renderPart(FiguraModelPart part, int[] remainingComplexity, boolean prevPredicate) {
        FiguraMod.pushProfiler(part.name);

        PartCustomization custom = part.customization;

        // test the current filter scheme
        FiguraMod.pushProfiler("predicate");
        Boolean thisPassedPredicate = currentFilterScheme.test(part.parentType, prevPredicate);
        if (thisPassedPredicate == null || (!custom.visible)) {
            if (part.parentType.isRenderLayer)
                part.savedCustomization = customizationStack.peek();
            FiguraMod.popProfiler(2);
            return true;
        }

        // calculate part transforms

        // calculate vanilla parent
        FiguraMod.popPushProfiler("copyVanillaPart");
        part.applyVanillaTransforms(vanillaModelData);
        part.applyExtraTransforms(customizationStack.peek());

        // visibility
        FiguraMod.popPushProfiler("checkVanillaVisible");
        if (!ignoreVanillaVisibility && custom.vanillaVisible != null && !custom.vanillaVisible) {
            FiguraMod.popPushProfiler("removeVanillaTransforms");
            part.resetVanillaTransforms();
            FiguraMod.popProfiler(2);
            return true;
        }

        // pre render function
        // Quasar MC: no per-part scripts in extra draws (physbones step there); parts keep what this frame's main draw set
        if (part.preRender != null && !org.figuramc.figura.quasar.QuasarRenderPasses.extraPass) {
            FiguraMod.popPushProfiler("preRenderFunction");
            long qt = org.figuramc.figura.quasar.FiguraTimings.start();
            avatar.run(part.preRender, avatar.render, tickDelta, avatar.renderMode.name(), part);
            org.figuramc.figura.quasar.FiguraTimings.stopModel(org.figuramc.figura.quasar.FiguraTimings.ModelPart.PART_SCRIPTS, qt);
        }

        // recalculate stuff
        FiguraMod.popPushProfiler("calculatePartMatrices");
        custom.recalculate();

        // void blocked matrices
        // that's right, check only for previous predicate
        FiguraMat4 positionCopy = null;
        FiguraMat3 normalCopy = null;
        boolean voidMatrices = !allowHiddenTransforms && !prevPredicate;
        if (voidMatrices) {
            FiguraMod.popPushProfiler("clearMatrices");
            positionCopy = custom.positionMatrix.copy();
            normalCopy = custom.normalMatrix.copy();
            custom.positionMatrix.reset();
            custom.normalMatrix.reset();
        }

        // push stack
        FiguraMod.popPushProfiler("pushCustomizationStack");
        customizationStack.push(custom);

        // restore variables
        if (voidMatrices) {
            FiguraMod.popPushProfiler("restoreMatrices");
            custom.positionMatrix.set(positionCopy);
            custom.normalMatrix.set(normalCopy);
        }

        if (thisPassedPredicate) {
            // recalculate world matrices
            FiguraMod.popPushProfiler("worldMatrices");
            // Quasar MC: extra draws (shadow passes) use another camera; their world matrices would overwrite the ones
            // physics / jiggle scripts read next frame (partToWorldMatrix), so they keep this frame's main-view values
            if (allowMatrixUpdate && !org.figuramc.figura.quasar.QuasarRenderPasses.extraPass) {
                FiguraMat4 mat = partToWorldMatrices(custom);
                part.savedPartToWorldMat.set(mat);
            }

            // recalculate light
            FiguraMod.popPushProfiler("calculateLight");
            Level l;
            if (custom.light != null) {
                updateLight = false;
                pivotOffsetter.light = custom.light;
            }
            else if (updateLight && (l = Minecraft.getInstance().level) != null) {
                // Quasar MC: most parts of an avatar sit in the same one or two blocks, so reuse the
                // last light lookup when the part is in the same block (two world lookups per part before)
                FiguraMat4 m = part.savedPartToWorldMat;
                int bx = (int) Math.floor(m.v14), by = (int) Math.floor(m.v24), bz = (int) Math.floor(m.v34);
                if (l != quasarLightLevel || bx != quasarLightX || by != quasarLightY || bz != quasarLightZ) {
                    net.minecraft.core.BlockPos bp = new net.minecraft.core.BlockPos(bx, by, bz);
                    quasarLight = LightCoordsUtil.pack(l.getBrightness(LightLayer.BLOCK, bp), l.getBrightness(LightLayer.SKY, bp));
                    quasarLightLevel = l;
                    quasarLightX = bx;
                    quasarLightY = by;
                    quasarLightZ = bz;
                }
                customizationStack.peek().light = quasarLight;
            }

            if (custom.alpha != null)
                pivotOffsetter.alpha = custom.alpha;
            if (custom.overlay != null)
                pivotOffsetter.overlay = custom.overlay;
        }

        // mid render function
        // Quasar MC: no per-part scripts in extra draws (physbones step there); parts keep what this frame's main draw set
        if (part.midRender != null && !org.figuramc.figura.quasar.QuasarRenderPasses.extraPass) {
            FiguraMod.popPushProfiler("midRenderFunction");
            long qt = org.figuramc.figura.quasar.FiguraTimings.start();
            avatar.run(part.midRender, avatar.render, tickDelta, avatar.renderMode.name(), part);
            org.figuramc.figura.quasar.FiguraTimings.stopModel(org.figuramc.figura.quasar.FiguraTimings.ModelPart.PART_SCRIPTS, qt);
        }

        // render this
        FiguraMod.popPushProfiler("pushVertices");
        long qv = org.figuramc.figura.quasar.FiguraTimings.start();
        boolean breakRender = thisPassedPredicate && !part.pushVerticesImmediate(this, remainingComplexity);
        org.figuramc.figura.quasar.FiguraTimings.stopModel(org.figuramc.figura.quasar.FiguraTimings.ModelPart.VERTICES, qv);

        // render extras
        FiguraMod.popPushProfiler("extras");
        if (!breakRender && thisPassedPredicate) {
            boolean renderPivot = shouldRenderPivots > 0;
            boolean renderTasks = !part.renderTasks.isEmpty();
            boolean renderPivotParts = part.parentType.isPivot && allowPivotParts;

            if (renderPivot || renderTasks || renderPivotParts) {
                // fix light and overlay
                PartCustomization parent = customizationStack.peek();
                int light = parent.light != null ? parent.light : LightCoordsUtil.FULL_BRIGHT;
                int overlay = parent.overlay != null ? parent.overlay : OverlayTexture.NO_OVERLAY;

                // fix pivots
                FiguraMod.pushProfiler("fixMatricesPivot");

                FiguraVec3 pivot = custom.getPivot().copy().add(custom.getOffsetPivot());
                pivotOffsetter.setPos(pivot);
                pivotOffsetter.recalculate();
                customizationStack.push(pivotOffsetter);

                PartCustomization peek = customizationStack.peek();

                // render pivot indicators
                if (renderPivot) {
                    FiguraMod.popPushProfiler("renderPivotCube");
                    renderPivot(part, peek);
                }

                // render tasks
                if (renderTasks) {
                    FiguraMod.popPushProfiler("renderTasks");
                    interceptRendersIntoFigura = false;
                    for (RenderTask task : part.renderTasks.values()) {
                        if (!task.shouldRender())
                            continue;
                        int neededComplexity = task.getComplexity();
                        if (neededComplexity > remainingComplexity[0])
                            break;
                        FiguraMod.pushProfiler(task.getName());
                        task.render(customizationStack, bufferSource, light, overlay);
                        remainingComplexity[0] -= neededComplexity;
                        FiguraMod.popProfiler();
                    }
                    interceptRendersIntoFigura = true;
                }

                customizationStack.pop();
                FiguraMod.popProfiler();
            }
        }

        // render children
        FiguraMod.popPushProfiler("children");
        for (FiguraModelPart child : List.copyOf(part.children)) {
            if (!renderPart(child, remainingComplexity, thisPassedPredicate)) {
                breakRender = true;
                break;
            }
        }

        // reset the parent
        FiguraMod.popPushProfiler("removeVanillaTransforms");
        part.resetVanillaTransforms();

        // post render function
        // Quasar MC: no per-part scripts in extra draws (physbones step there); parts keep what this frame's main draw set
        if (part.postRender != null && !org.figuramc.figura.quasar.QuasarRenderPasses.extraPass) {
            FiguraMod.popPushProfiler("postRenderFunction");
            long qt = org.figuramc.figura.quasar.FiguraTimings.start();
            avatar.run(part.postRender, avatar.render, tickDelta, avatar.renderMode.name(), part);
            org.figuramc.figura.quasar.FiguraTimings.stopModel(org.figuramc.figura.quasar.FiguraTimings.ModelPart.PART_SCRIPTS, qt);
        }

        // pop
        customizationStack.pop();
        FiguraMod.popProfiler(2);

        return !breakRender;
    }


    protected boolean getPartComplexity(FiguraModelPart part, int[] remainingComplexity, boolean prevPredicate) {
        PartCustomization custom = part.customization;

        // test the current filter scheme
        Boolean thisPassedPredicate = currentFilterScheme.test(part.parentType, prevPredicate);
        if (thisPassedPredicate == null || (!custom.visible)) {
            return true;
        }

        // visibility
        if (!ignoreVanillaVisibility && custom.vanillaVisible != null && !custom.vanillaVisible) {
            return true;
        }

        // calculate this part's complexity
        FiguraMod.popPushProfiler("pushVertices");
        boolean breakRender = thisPassedPredicate && !part.calculateComplexity(remainingComplexity);

        // calculate extras
        if (!breakRender && thisPassedPredicate) {
            boolean renderTasks = !part.renderTasks.isEmpty();
            // add tasks
            if (renderTasks) {

                for (RenderTask task : part.renderTasks.values()) {
                    if (!task.shouldRender())
                        continue;
                    int neededComplexity = task.getComplexity();
                    if (neededComplexity > remainingComplexity[0])
                        break;
                    FiguraMod.pushProfiler(task.getName());
                    remainingComplexity[0] -= neededComplexity;
                    FiguraMod.popProfiler();
                }
            }
        }

        // calculate children
        for (FiguraModelPart child : List.copyOf(part.children)) {
            if (!getPartComplexity(child, remainingComplexity, thisPassedPredicate)) {
                breakRender = true;
                break;
            }
        }
        return !breakRender;
    }

    protected void renderPivot(FiguraModelPart part, PartCustomization customization) {
        boolean group = part.customization.partType == PartCustomization.PartType.GROUP;
        FiguraVec3 color = group ? ColorUtils.Colors.FIGURA_BLUE.vec : ColorUtils.Colors.AWESOME_BLUE.vec;
        double boxSize = group ? 1 / 16d : 1 / 32d;
        boxSize /= Math.max(Math.cbrt(part.savedPartToWorldMat.det()), 0.02);

        PoseStack stack = customization.copyIntoGlobalPoseStack();

        renderLineBox(stack.last(), bufferSource.getBuffer(RenderTypes.lines()),
                -boxSize, -boxSize, -boxSize,
                boxSize, boxSize, boxSize,
                (float) color.x, (float) color.y, (float) color.z, 1f);

        if (bufferSource instanceof FiguraBufferSource bs) {
            bs.endBatch(RenderTypes.lines());
        }
    }

    public static void renderLineBox(PoseStack.Pose pose, VertexConsumer vertices, double x1, double y1, double z1, double x2, double y2, double z2, float r, float g, float b, float a) {
        renderLineBox(pose, vertices, x1, y1, z1, x2, y2, z2, r, g, b, a, 1.0F);
    }

    public static void renderLineBox(PoseStack.Pose pose, VertexConsumer vertices, double x1, double y1, double z1, double x2, double y2, double z2, float r, float g, float b, float a, float lineWidth) {
        float f = (float)x1;
        float h = (float)y1;
        float i = (float)z1;
        float j = (float)x2;
        float k = (float)y2;
        float l = (float)z2;
        vertices.addVertex(pose, f, h, i).setColor(r, g, b, a).setNormal(pose, 1.0F, 0.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, h, i).setColor(r, g, b, a).setNormal(pose, 1.0F, 0.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, h, i).setColor(r, g, b, a).setNormal(pose, 0.0F, 1.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, k, i).setColor(r, g, b, a).setNormal(pose, 0.0F, 1.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, h, i).setColor(r, g, b, a).setNormal(pose, 0.0F, 0.0F, 1.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, h, l).setColor(r, g, b, a).setNormal(pose, 0.0F, 0.0F, 1.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, h, i).setColor(r, g, b, a).setNormal(pose, 0.0F, 1.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, k, i).setColor(r, g, b, a).setNormal(pose, 0.0F, 1.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, k, i).setColor(r, g, b, a).setNormal(pose, -1.0F, 0.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, k, i).setColor(r, g, b, a).setNormal(pose, -1.0F, 0.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, k, i).setColor(r, g, b, a).setNormal(pose, 0.0F, 0.0F, 1.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, k, l).setColor(r, g, b, a).setNormal(pose, 0.0F, 0.0F, 1.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, k, l).setColor(r, g, b, a).setNormal(pose, 0.0F, -1.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, h, l).setColor(r, g, b, a).setNormal(pose, 0.0F, -1.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, h, l).setColor(r, g, b, a).setNormal(pose, 1.0F, 0.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, h, l).setColor(r, g, b, a).setNormal(pose, 1.0F, 0.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, h, l).setColor(r, g, b, a).setNormal(pose, 0.0F, 0.0F, -1.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, h, i).setColor(r, g, b, a).setNormal(pose, 0.0F, 0.0F, -1.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, f, k, l).setColor(r, g, b, a).setNormal(pose, 1.0F, 0.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, k, l).setColor(r, g, b, a).setNormal(pose, 1.0F, 0.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, h, l).setColor(r, g, b, a).setNormal(pose, 0.0F, 1.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, k, l).setColor(r, g, b, a).setNormal(pose, 0.0F, 1.0F, 0.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, k, i).setColor(r, g, b, a).setNormal(pose, 0.0F, 0.0F, 1.0F).setLineWidth(lineWidth);
        vertices.addVertex(pose, j, k, l).setColor(r, g, b, a).setNormal(pose, 0.0F, 0.0F, 1.0F).setLineWidth(lineWidth);
    }

    protected void savePivotTransform(ParentType parentType, PartCustomization customization) {
        FiguraMat4 currentPosMat = customization.getPositionMatrix();
        FiguraMat3 currentNormalMat = customization.getNormalMatrix();
        ConcurrentLinkedQueue<Pair<FiguraMat4, FiguraMat3>> queue = pivotCustomizations.computeIfAbsent(parentType, p -> new ConcurrentLinkedQueue<>());
        queue.add(new Pair<>(currentPosMat, currentNormalMat)); // These are COPIES, so ok to add
    }

    // Quasar MC: scratch matrices; both callers copy the result into the part (savedPartToWorldMat.set)
    private final FiguraMat4 quasarPeekScratch = FiguraMat4.of();
    private final FiguraMat4 quasarTranslationScratch = FiguraMat4.of();

    protected FiguraMat4 partToWorldMatrices(PartCustomization cust) {
        FiguraMat4 customizePeek = quasarPeekScratch.set(customizationStack.peek().positionMatrix);
        // Translate by the inverse matrix of the camera position, as of 1.20.5 it is no longer dependent on camera rot.
        customizePeek.multiply(CAMERA_POS_TO_WORLD_MATRIX);
        FiguraVec3 piv = cust.getPivot();

        FiguraMat4 translation = quasarTranslationScratch.reset();
        translation.translate(piv);
        customizePeek.rightMultiply(translation);

        return customizePeek;
    }

    protected void calculatePartMatrices(FiguraModelPart part) {
        FiguraMod.pushProfiler(part.name);

        PartCustomization custom = part.customization;

        // Store old visibility, but overwrite it in case we only want to render certain parts
        FiguraMod.pushProfiler("predicate");
        Boolean thisPassedPredicate = currentFilterScheme.test(part.parentType, true);
        if (thisPassedPredicate == null) {
            FiguraMod.popProfiler(2);
            return;
        }

        // calculate part transforms

        // calculate vanilla parent
        FiguraMod.popPushProfiler("copyVanillaPart");
        part.applyVanillaTransforms(vanillaModelData);
        part.applyExtraTransforms(customizationStack.peek());

        // push customization stack
        FiguraMod.popPushProfiler("calculatePartMatrices");
        custom.recalculate();
        FiguraMod.popPushProfiler("applyOnStack");
        customizationStack.push(custom);

        // render extras
        if (thisPassedPredicate) {
            // part to world matrices
            FiguraMod.popPushProfiler("worldMatrices");
            if (!org.figuramc.figura.quasar.QuasarRenderPasses.extraPass) { // Quasar MC: see above
                FiguraMat4 mat = partToWorldMatrices(custom);
                part.savedPartToWorldMat.set(mat);
            }

            // pivot parts
            if (allowPivotParts && part.parentType.isPivot) {
                FiguraMod.popPushProfiler("savePivotParts");
                FiguraVec3 pivot = custom.getPivot().copy().add(custom.getOffsetPivot());
                pivotOffsetter.setPos(pivot);
                pivotOffsetter.recalculate();
                customizationStack.push(pivotOffsetter);

                savePivotTransform(part.parentType, customizationStack.peek());

                customizationStack.pop();
            }
        }

        // render children
        FiguraMod.popPushProfiler("children");
        for (FiguraModelPart child : part.children)
            calculatePartMatrices(child);

        // reset the parent
        part.resetVanillaTransforms();

        // pop
        customizationStack.pop();
        FiguraMod.popProfiler(2);
    }

    public void pushFaces(int faceCount, int[] remainingComplexity, FiguraTextureSet textureSet, List<Vertex> vertices) {
        // Handle cases that we can quickly
        if (faceCount == 0 || vertices.isEmpty())
            return;

        PartCustomization customization = customizationStack.peek();

        VertexData primary = getTexture(customization, textureSet, true);
        VertexData secondary = getTexture(customization, textureSet, false);

        if (primary.renderType == null && secondary.renderType == null) {
            remainingComplexity[0] += faceCount;
            return;
        }

        if (primary.renderType != null && !quasarPushGpu(faceCount, primary, customization, textureSet, vertices)) {
            if (quasarGpuPass) org.figuramc.figura.quasar.GpuAvatars.noteCpuPart(quasarPartName,
                    quasarCpuReason(faceCount, primary, customization, vertices));
            pushToBuffer(faceCount, primary, customization, textureSet, quasarCpuVertices(vertices));
        }
        if (secondary.renderType != null) {
            if (quasarGpuPass) org.figuramc.figura.quasar.GpuAvatars.noteCpuPart(quasarPartName,
                    "second layer " + customization.getSecondaryRenderType());
            pushToBuffer(faceCount, secondary, customization, textureSet, quasarCpuVertices(vertices));
        }
    }

    /// Quasar MC gpu-skin-1: a skinned mesh handed over unbent gets bent on the CPU for a layer the GPU didn't take
    /// (the deform reuses its result for a second layer of the same pose)
    private List<Vertex> quasarCpuVertices(List<Vertex> vertices) {
        if (quasarGpuSkin == null || quasarGpuSkinSource == null) return vertices;
        List<Vertex> bent = quasarGpuSkin.deform(quasarGpuSkinSource).get(quasarGpuTexture);
        return bent != null ? bent : vertices;
    }

    /// Quasar MC: plain cutout parts drawn from the avatar's GPU mesh (see GpuAvatars); false = use the CPU path
    private boolean quasarPushGpu(int faceCount, VertexData data, PartCustomization customization, FiguraTextureSet textureSet, List<Vertex> vertices) {
        if (!quasarGpuPass || quasarGpuPart == null || translucent || glowing || data.fullBright || data.vertexOffset != 0
                || !quasarGpuType(customization.getPrimaryRenderType()) || faceCount * 4 != vertices.size())
            return false;
        int tint = org.figuramc.figura.quasar.QuasarTint.active;
        float tr = tint == -1 ? 1f : ((tint >> 16) & 0xFF) / 255f;
        float tg = tint == -1 ? 1f : ((tint >> 8) & 0xFF) / 255f;
        float tb = tint == -1 ? 1f : (tint & 0xFF) / 255f;
        return org.figuramc.figura.quasar.GpuAvatars.push(avatar, quasarGpuPart, quasarGpuTexture, data.renderType, vertices,
                customization.positionMatrix, customization.uvMatrix, 1.0 / textureSet.getWidth(), 1.0 / textureSet.getHeight(),
                (float) data.color.x * tr, (float) data.color.y * tg, (float) data.color.z * tb, customization.alpha,
                customization.light, customization.overlay, quasarGpuSkin);
    }

    /// cpu-parts-diag-1: why quasarPushGpu sent this part to the CPU path (first failing condition, same order)
    private String quasarCpuReason(int faceCount, VertexData data, PartCustomization customization, List<Vertex> vertices) {
        if (quasarGpuPart == null) return "skinned, bones not on GPU";
        if (translucent) return "avatar drawn translucent";
        if (glowing) return "glowing outline";
        if (data.fullBright) return "full bright";
        if (data.vertexOffset != 0) return "offset layer";
        if (!quasarGpuType(customization.getPrimaryRenderType())) return "render type " + customization.getPrimaryRenderType();
        if (faceCount * 4 != vertices.size()) return "face count " + faceCount + " / " + vertices.size() + " verts";
        return "GPU push refused";
    }

    /// render types whose vanilla pipeline is a plain entity pipeline the GPU avatar shader can stand in for
    private static boolean quasarGpuType(FiguraRenderTypes t) {
        return t == FiguraRenderTypes.CUTOUT || t == FiguraRenderTypes.CUTOUT_CULL
                || t == FiguraRenderTypes.TRANSLUCENT || t == FiguraRenderTypes.TRANSLUCENT_CULL;
    }

    private VertexData getTexture(PartCustomization customization, FiguraTextureSet textureSet, boolean primary) {
        FiguraRenderTypes types = primary ? customization.getPrimaryRenderType() : customization.getSecondaryRenderType();
        TextureCustomization texture = primary ? customization.primaryTexture : customization.secondaryTexture;
        VertexData ret = new VertexData();

        if (types == FiguraRenderTypes.NONE)
            return ret;

        // get texture
        Identifier id = textureSet.getOverrideTexture(avatar.owner, texture);

        // color
        ret.color = primary ? customization.color : customization.color2;

        // primary
        ret.primary = primary;

        // get render type
        if (id != null) {
            if (translucent) {
                ret.renderType = RenderTypes.entityTranslucentCull(id);
                return ret;
            }
            if (glowing) {
                ret.renderType = RenderTypes.outline(id);
                return ret;
            }
        }

        if (types == null)
            return ret;

        if (offsetRenderLayers && !primary && types.isOffset())
            ret.vertexOffset = FiguraMod.VERTEX_OFFSET;

        // Switch to cutout with fullbright if the iris emissive fix is enabled
        if (doIrisEmissiveFix && types == FiguraRenderTypes.EMISSIVE) {
            ret.fullBright = true;
            ret.renderType = FiguraRenderTypes.TRANSLUCENT_CULL.get(id);
        } else {
            // Quasar MC: translucent parts whose texture has no blending pixels, at full opacity, draw as cutout:
            // pixel-identical, but cutout needs no back-to-front sorting (6.5 % of the render thread on 2026-12-11)
            if ((types == FiguraRenderTypes.TRANSLUCENT || types == FiguraRenderTypes.TRANSLUCENT_CULL)
                    && (customization.alpha == null || customization.alpha >= 0.999f)) {
                org.figuramc.figura.model.rendering.texture.FiguraTexture ft = textureSet.quasarTextureFor(texture, id);
                if (ft != null && !ft.quasarHasPartialAlpha())
                    types = types == FiguraRenderTypes.TRANSLUCENT ? FiguraRenderTypes.CUTOUT : FiguraRenderTypes.CUTOUT_CULL;
            }
            ret.renderType = types.get(id);
        }

        return ret;
    }

    private static final FiguraVec4 pos = FiguraVec4.of();
    private static final FiguraVec3 normal = FiguraVec3.of();
    private static final FiguraVec3 uv = FiguraVec3.of(0, 0, 1);
    private void pushToBuffer(int faceCount, VertexData vertexData, PartCustomization customization, FiguraTextureSet textureSet, List<Vertex> vertices) {
        int vertCount = faceCount * 4;

        // Quasar MC: same math as before, written out by hand so building an avatar doesn't allocate
        // per vertex (the old normalized() call made a new vector for every vertex) or go through
        // generic vector objects.
        final double uScale = 1.0 / textureSet.getWidth();
        final double vScale = 1.0 / textureSet.getHeight();

        int overlay = customization.overlay;
        int light = vertexData.fullBright ? LightCoordsUtil.FULL_BRIGHT : customization.light;
        // Quasar MC: Quasium's colored-light tint (glowing parts: emissive layer or full-bright keep their own color)
        int tint = vertexData.fullBright || !vertexData.primary ? -1 : org.figuramc.figura.quasar.QuasarTint.active;
        final float tr = tint == -1 ? 1f : ((tint >> 16) & 0xFF) / 255f;
        final float tg = tint == -1 ? 1f : ((tint >> 8) & 0xFF) / 255f;
        final float tb = tint == -1 ? 1f : (tint & 0xFF) / 255f;

        VERTEX_BUFFER.getBufferFor(vertexData.renderType, vertexData.primary, vertexConsumer -> {
            final FiguraMat4 pm = customization.positionMatrix;
            final FiguraMat3 nm = customization.normalMatrix;
            final FiguraMat3 um = customization.uvMatrix;
            final double offset = vertexData.vertexOffset;
            final float r = (float) vertexData.color.x * tr, g = (float) vertexData.color.y * tg, b = (float) vertexData.color.z * tb;
            final float a = customization.alpha;
            final boolean recordNow = org.figuramc.figura.quasar.AvatarRate.recording();

            for (int i = 0; i < vertCount; i++) {
                Vertex vertex = vertices.get(i);
                double x = vertex.x, y = vertex.y, z = vertex.z;

                double px = pm.v11 * x + pm.v12 * y + pm.v13 * z + pm.v14;
                double py = pm.v21 * x + pm.v22 * y + pm.v23 * z + pm.v24;
                double pz = pm.v31 * x + pm.v32 * y + pm.v33 * z + pm.v34;
                if (offset != 0) {
                    double pw = pm.v41 * x + pm.v42 * y + pm.v43 * z + pm.v44;
                    double len = Math.sqrt(px * px + py * py + pz * pz + pw * pw);
                    if (len > 0) {
                        double k = offset / len;
                        px += px * k;
                        py += py * k;
                        pz += pz * k;
                    }
                }

                double nx = vertex.nx, ny = vertex.ny, nz = vertex.nz;
                double tnx = nm.v11 * nx + nm.v12 * ny + nm.v13 * nz;
                double tny = nm.v21 * nx + nm.v22 * ny + nm.v23 * nz;
                double tnz = nm.v31 * nx + nm.v32 * ny + nm.v33 * nz;

                double u = vertex.u * uScale, v = vertex.v * vScale;
                double tu = um.v11 * u + um.v12 * v + um.v13;
                double tv = um.v21 * u + um.v22 * v + um.v23;

                if (vertexConsumer != null) vertexConsumer
                        .addVertex((float) px, (float) py, (float) pz)
                        .setColor(r, g, b, a)
                        .setUv((float) tu, (float) tv)
                        .setOverlay(overlay)
                        .setLight(light)
                        .setNormal((float) tnx, (float) tny, (float) tnz)
                        .setLineWidth(1.0F);
                if (recordNow)
                    org.figuramc.figura.quasar.AvatarRate.record((float) px, (float) py, (float) pz, r, g, b, a,
                            (float) tu, (float) tv, overlay, light, (float) tnx, (float) tny, (float) tnz);
            }
        });
    }

    private static class VertexData {
        public RenderType renderType;
        public boolean fullBright;
        public float vertexOffset;
        public FiguraVec3 color;
        public boolean primary;
    }

    private static class VertexBuffer {
        private final HashMap<RenderType, List<Consumer<VertexConsumer>>> primaryBuffers = new LinkedHashMap<>();
        private final HashMap<RenderType, List<Consumer<VertexConsumer>>> secondaryBuffers = new LinkedHashMap<>();

        public void getBufferFor(RenderType renderType, boolean primary, Consumer<VertexConsumer> consumer) {
            HashMap<RenderType, List<Consumer<VertexConsumer>>> buffer = primary ? primaryBuffers : secondaryBuffers;
            List<Consumer<VertexConsumer>> list = buffer.computeIfAbsent(renderType, renderType1 -> new ArrayList<>());
            list.add(consumer);
        }

        public void consume(boolean primary, FiguraBufferSource bufferSource) {
            HashMap<RenderType, List<Consumer<VertexConsumer>>> map = primary ? primaryBuffers : secondaryBuffers;
            for (Map.Entry<RenderType, List<Consumer<VertexConsumer>>> entry : map.entrySet()) {
                RenderType renderType = entry.getKey();
                org.figuramc.figura.quasar.AvatarRate.beginBatch(renderType, primary);
                if (renderType == RenderTypes.lines() || renderType == RenderTypes.linesTranslucent())
                    org.figuramc.figura.quasar.AvatarRate.invalidateRecording();
                // Quasar MC gpu-direct-1: a direct batch is only recorded (null consumer) and drawn from its GPU copy
                boolean direct = org.figuramc.figura.quasar.AvatarRate.directBatch();
                VertexConsumer vertexConsumer = direct ? null : bufferSource.getBuffer(renderType);
                List<Consumer<VertexConsumer>> consumers = entry.getValue();
                for (Consumer<VertexConsumer> consumer : consumers)
                    consumer.accept(vertexConsumer);

                if (!direct && bufferSource instanceof FiguraBufferSource bs) {
                    if (renderType == RenderTypes.lines() || renderType == RenderTypes.linesTranslucent() || renderType == FiguraRenderTypes.FiguraRenderType.SOLID) {
                        bs.endBatch(renderType);
                    }
                }
            }
            map.clear();
        }
    }
}
