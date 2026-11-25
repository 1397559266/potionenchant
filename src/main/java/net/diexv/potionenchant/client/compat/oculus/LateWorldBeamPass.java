package net.diexv.potionenchant.client.compat.oculus;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Camera;
import net.minecraft.world.phys.Vec3;

/**
 * Oculus 光影包下的「世界空间光柱」延迟渲染 pass。
 *
 * <p>根因：光影包把世界渲染进自己的 buffer（colortex 等），并在
 * {@code GameRenderer.renderLevel} 的末尾才合成到主渲染目标。
 * 因此 {@code RenderLevelStageEvent.AFTER_LEVEL} 里直接画进世界目标的光柱，
 * 会在合成时被整套覆盖，表现为「光影下光柱完全不可见」。</p>
 *
 * <p>解决办法与本模组星空物品/粒子的 Oculus 兼容一致：把光柱推迟到光影包合成之后
 * （{@code GameRenderer.renderLevel} 中手部渲染之前）再画，此时直接写入主渲染目标，
 * 光柱就能叠在光影合成结果之上正常可见。</p>
 *
 * <p>用法：{@code PoseStack view = LateWorldBeamPass.begin(camera);} →
 * 用该 view 画光柱 → {@code bufferSource.endBatch(renderType);} → {@code LateWorldBeamPass.end();}
 * （endBatch 必须放在 end() 之前，因为顶点里已经带了视图变换、绘制时 ModelViewMat 需要是单位阵）</p>
 */
public final class LateWorldBeamPass {

    /**
     * 绑定主渲染目标并重建 AFTER_LEVEL 使用的世界视图矩阵。
     * 返回的 PoseStack 即「视图矩阵」，顶点数据由调用方写入。
     */
    public static PoseStack begin(Camera camera) {
        LateShaderLayerState.prepareMainTargetPass();

        // 与 AFTER_LEVEL 光柱渲染保持一致：ModelViewMat 置为单位阵，视图变换直接烘进顶点
        PoseStack modelViewStack = RenderSystem.getModelViewStack();
        modelViewStack.pushPose();
        modelViewStack.last().pose().identity();
        RenderSystem.applyModelViewMatrix();

        Vec3 cameraPos = camera.getPosition();
        PoseStack view = new PoseStack();
        view.mulPose(Axis.XP.rotationDegrees(camera.getXRot()));
        view.mulPose(Axis.YP.rotationDegrees(camera.getYRot() + 180.0F));
        view.translate((float) -cameraPos.x, (float) -cameraPos.y, (float) -cameraPos.z);
        return view;
    }

    /** 还原模型视图矩阵与渲染状态。 */
    public static void end() {
        RenderSystem.getModelViewStack().popPose();
        RenderSystem.applyModelViewMatrix();
        LateShaderLayerState.finishMainTargetPass();
    }

    private LateWorldBeamPass() {}
}
