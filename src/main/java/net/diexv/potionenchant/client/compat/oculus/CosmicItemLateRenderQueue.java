package net.diexv.potionenchant.client.compat.oculus;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.diexv.potionenchant.SkyRender.client.model.CosmicBakeModel;
import net.diexv.potionenchant.SkyRender.client.model.DiexvSwordVoxelMesh;
import net.diexv.potionenchant.SkyRender.client.shader.DiexvSwordShaders;
import net.diexv.potionenchant.client.renderer.CutterAttackAnimation;
import net.diexv.potionenchant.client.renderer.SwordAuraRenderer;
import net.diexv.potionenchant.client.renderer.coderain.CodeRainRenderer;
import net.diexv.potionenchant.client.renderer.gl.PolygonRenderer;
import net.diexv.potionenchant.SkyRender.client.shader.AvaritiaShaders;
import net.diexv.potionenchant.item.ModItems;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

public final class CosmicItemLateRenderQueue {
    private static final List<Entry> ENTRIES = new ArrayList<>();

    /** 诊断用：限制入队日志频率（每 2 秒最多一条） */
    private static long lastEnqueueLog = 0L;

    public static void enqueue(CosmicBakeModel renderer, ItemStack stack, ItemDisplayContext context, PoseStack poseStack, int packedLight, int packedOverlay, BakedModel model, RenderType renderType) {
        PoseStack.Pose pose = poseStack.last();
        // 诊断：把"到底有哪些上下文被延迟了"写进日志。
        // 若这里出现 GUI / FIRST_PERSON_* 之外的上下文，说明延迟判定过宽；
        // 若在 HUD 阶段（inWorld=false）仍出现 GUI，说明世界阶段标记泄漏 —— 两者都会造成
        // "物品栏里不渲染 / 别处多一个模型"。频率限制避免刷屏。
        long now = System.currentTimeMillis();
        if (now - lastEnqueueLog > 2_000L) {
            lastEnqueueLog = now;
            net.diexv.potionenchant.PotionEnchantMod.LOGGER.info(
                    "[Oculus延迟] 入队 context={} item={} inWorld={} 队列长度={}",
                    context, net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()),
                    WorldRenderPhase.isInWorldRender(), ENTRIES.size() + 1);
        }
        ENTRIES.add(new Entry(renderer, stack.copy(), context, new Matrix4f(pose.pose()), new Matrix3f(pose.normal()), new Matrix4f(RenderSystem.getModelViewMatrix()), new Matrix4f(RenderSystem.getProjectionMatrix()), packedLight, packedOverlay, model, renderType));
    }

    public static void renderBeforeHand() {
        renderMatchingEntries(false, false);
    }

    public static void renderAfterHand() {
        renderMatchingEntries(true, true);
    }

    public static void renderAfterLevel() {
        renderAfterHand();
    }

    private static void renderMatchingEntries(boolean includeFirstPersonHand, boolean clearSkippedEntries) {
        if (ENTRIES.isEmpty()) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            ENTRIES.clear();
            return;
        }

        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        Matrix4f previousProjection = new Matrix4f(RenderSystem.getProjectionMatrix());
        PoseStack modelViewStack = RenderSystem.getModelViewStack();
        modelViewStack.pushPose();
        try {
            LateShaderLayerState.prepareMainTargetPass();
            Iterator<Entry> iterator = ENTRIES.iterator();
            while (iterator.hasNext()) {
                Entry entry = iterator.next();
                if (isFirstPersonHandContext(entry.context()) && !includeFirstPersonHand) {
                    if (clearSkippedEntries) {
                        iterator.remove();
                    }
                    continue;
                }

                modelViewStack.last().pose().set(entry.modelView());
                RenderSystem.applyModelViewMatrix();
                RenderSystem.setProjectionMatrix(new Matrix4f(entry.projection()), VertexSorting.DISTANCE_TO_ORIGIN);

                PoseStack poseStack = new PoseStack();
                poseStack.last().pose().set(entry.pose());
                poseStack.last().normal().set(entry.normal());
                // DiexvSword（diexv_sword）：常态即体素多面体替代（剑形自实现模型）
                if (entry.stack().getItem() == ModItems.DIEXV_SWORD.get()
                        && DiexvSwordVoxelMesh.shouldVoxelReplace(entry.context())) {
                    DiexvSwordVoxelMesh.renderMesh(poseStack, buffers);
                }
                // 粒子特效：剑/code → 3D 环绕代码雨；其余 → 雪花
                // 必须走这个公共入口：挥砍期间它会给粒子加"不跟随模型挥动"的补偿
                CosmicBakeModel.renderItemParticles(entry.stack(), entry.context(), poseStack, buffers,
                        entry.packedLight(), entry.packedOverlay());
                // 月牙剑气：renderItem 在延迟分支就 return 了，第一人称剑气只能在延迟路径这里补画
                if (CutterAttackAnimation.isSwinging()
                        && (entry.context() == ItemDisplayContext.FIRST_PERSON_RIGHT_HAND
                            || entry.context() == ItemDisplayContext.FIRST_PERSON_LEFT_HAND)) {
                    SwordAuraRenderer.renderFirstPerson(poseStack, buffers);
                }
                entry.renderer().renderShaderLayer(entry.stack(), entry.context(), poseStack, buffers, entry.packedLight(), entry.packedOverlay(), entry.model(), entry.renderType(), true);

                // 冲刷分两步，顺序很重要：
                // 1) 先按【原来的固定顺序】冲刷自定义着色器层类型。
                //    这些 RenderType 各自绑定自定义 shader / 纹理状态，乱序冲刷（无参 endBatch() 是
                //    HashMap 迭代顺序）会把着色器与状态机搞乱，进而污染同一帧后续的 GUI/HUD 渲染
                //    —— 表现为"物品栏里不渲染""别处多出一个模型"这类问题。
                buffers.endBatch(AvaritiaShaders.COSMIC_ITEM_AFTER_LEVEL_RENDER_TYPE);
                buffers.endBatch(AvaritiaShaders.COSMIC_HAND_AFTER_LEVEL_RENDER_TYPE);
                buffers.endBatch(DiexvSwordShaders.SWORD_COSMIC_ITEM_AFTER_LEVEL_RENDER_TYPE);
                buffers.endBatch(DiexvSwordShaders.SWORD_COSMIC_HAND_AFTER_LEVEL_RENDER_TYPE);
                buffers.endBatch(PolygonRenderer.RenderTypes.HIGHLIGHT);
                buffers.endBatch(DiexvSwordShaders.DIEXVSWORD_MESH_RENDER_TYPE);
                // 2) 再冲刷"其余挂起类型"，把上一步没覆盖的几何清掉，避免顶点残留到别的阶段
                //    用错矩阵画出来（雪花粒子按贴图分类型；月牙剑气用 UNLIT_ADDITIVE）。
                //    放在最后，因此不会打乱第 1 步的自定义着色器顺序。
                buffers.endBatch();
                iterator.remove();
            }
        } finally {
            RenderSystem.setProjectionMatrix(previousProjection, VertexSorting.DISTANCE_TO_ORIGIN);
            modelViewStack.popPose();
            RenderSystem.applyModelViewMatrix();
            LateShaderLayerState.finishMainTargetPass();
            if (clearSkippedEntries) {
                ENTRIES.clear();
            }
        }
    }

    private static boolean isFirstPersonHandContext(ItemDisplayContext context) {
        return context == ItemDisplayContext.FIRST_PERSON_LEFT_HAND || context == ItemDisplayContext.FIRST_PERSON_RIGHT_HAND || context == ItemDisplayContext.GUI;
    }

    private record Entry(CosmicBakeModel renderer, ItemStack stack, ItemDisplayContext context, Matrix4f pose, Matrix3f normal, Matrix4f modelView, Matrix4f projection, int packedLight, int packedOverlay, BakedModel model, RenderType renderType) {}

    private CosmicItemLateRenderQueue() {}
}