package net.diexv.potionenchant.client.renderer.orbital;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat.Mode;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.math.Axis;
import net.diexv.potionenchant.PotionEnchantMod;
import net.diexv.potionenchant.client.compat.oculus.ItemShaderModCompat;
import net.diexv.potionenchant.client.compat.oculus.LateWorldBeamPass;
import net.diexv.potionenchant.client.renderer.gl.PolygonRenderer;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent.Stage;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber.Bus;
import org.joml.Matrix4f;

/**
 * 轨道轰击的世界渲染与屏幕特效（移植自 DiexvSwordV6 OrbitalStrikeRenderEvents）：
 *  - AFTER_LEVEL：世界光束（无光影时的直绘路径）
 *  - Oculus + 光影包：光影会在 renderLevel 末尾把世界 buffer 合成到主渲染目标，
 *    覆盖掉 AFTER_LEVEL 写入的光柱；改为延后到合成之后（renderOculusDeferredPass）绘制
 *  - GUI overlay（聊天栏之后）：花屏条带 + 白屏 —— GUI 全屏叠加天然兼容 Oculus/光影
 */
@EventBusSubscriber(modid = PotionEnchantMod.MODID, bus = Bus.FORGE, value = Dist.CLIENT)
public final class CreeperTankStrikeRenderEvents {

    private static final RandomSource RAND = RandomSource.create();
    private static long lastGlitch = 0L;
    private static int[] glitchOffsets = new int[0];
    private static int[] glitchHeights = new int[0];

    /** Oculus 光影包下本帧是否已把世界光柱延后（避免重复绘制） */
    private static boolean beamDeferredForOculus = false;
    /** 延后绘制时用的投影矩阵（AFTER_LEVEL 时刻的世界投影，保证与直绘路径完全一致） */
    private static final Matrix4f deferredProjection = new Matrix4f();

    private CreeperTankStrikeRenderEvents() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != Stage.AFTER_LEVEL) return;
        if (ItemShaderModCompat.isRenderingShadowPass()) return;
        if (!CreeperTankStrikeRenderer.isActive()) return;
        if (ItemShaderModCompat.isOculusShaderPackActive()) {
            // 光影包下此刻绘制的光柱会被最终合成覆盖 → 延后到合成之后
            beamDeferredForOculus = true;
            deferredProjection.set(RenderSystem.getProjectionMatrix());
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        MultiBufferSource.BufferSource buf = mc.renderBuffers().bufferSource();
        Camera cam = event.getCamera();
        Vec3 camPos = cam.getPosition();
        PoseStack mv = RenderSystem.getModelViewStack();
        mv.pushPose();
        mv.last().pose().identity();
        RenderSystem.applyModelViewMatrix();
        try {
            PoseStack view = new PoseStack();
            view.mulPose(Axis.XP.rotationDegrees(cam.getXRot()));
            view.mulPose(Axis.YP.rotationDegrees(cam.getYRot() + 180.0F));
            view.translate((float) -camPos.x, (float) -camPos.y, (float) -camPos.z);
            CreeperTankStrikeRenderer.render(view, buf, event.getPartialTick());
            buf.endBatch(PolygonRenderer.RenderTypes.UNLIT_ADDITIVE);
        } finally {
            mv.popPose();
            RenderSystem.applyModelViewMatrix();
        }
    }

    /**
     * Oculus 光影包下的延迟光柱 pass：由 {@code CosmicAfterLevelMixin} 在光影包合成完成后
     * （GameRenderer.renderLevel 手部渲染之前 / 末尾兜底）调用，直接写入主渲染目标。
     */
    public static void renderOculusDeferredPass(float partialTick) {
        if (!beamDeferredForOculus) return;
        beamDeferredForOculus = false;
        if (!ItemShaderModCompat.isOculusShaderPackActive()) return;
        if (!CreeperTankStrikeRenderer.isActive()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        Camera cam = mc.gameRenderer.getMainCamera();
        if (cam == null) return;
        MultiBufferSource.BufferSource buf = mc.renderBuffers().bufferSource();
        Matrix4f previousProjection = new Matrix4f(RenderSystem.getProjectionMatrix());
        PoseStack view = LateWorldBeamPass.begin(cam);
        try {
            RenderSystem.setProjectionMatrix(new Matrix4f(deferredProjection), VertexSorting.DISTANCE_TO_ORIGIN);
            CreeperTankStrikeRenderer.render(view, buf, partialTick);
            buf.endBatch(PolygonRenderer.RenderTypes.UNLIT_ADDITIVE);
        } finally {
            LateWorldBeamPass.end();
            RenderSystem.setProjectionMatrix(previousProjection, VertexSorting.DISTANCE_TO_ORIGIN);
        }
    }

    @SubscribeEvent
    public static void onGuiOverlayPost(RenderGuiOverlayEvent.Post event) {
        if (event.getOverlay() != VanillaGuiOverlay.CHAT_PANEL.type()) return;
        if (!CreeperTankStrikeRenderer.isActive()) return;
        Minecraft mc = Minecraft.getInstance();
        int w = mc.getWindow().getGuiScaledWidth();
        int h = mc.getWindow().getGuiScaledHeight();
        Matrix4f m = event.getGuiGraphics().pose().last().pose();
        float glitch = CreeperTankStrikeRenderer.getScreenEffectIntensity();
        if (glitch > 0.01F) renderGlitch(m, w, h, glitch);
        float white = CreeperTankStrikeRenderer.getWhiteScreenAlpha();
        if (white > 0.001F) renderWhite(m, w, h, white);
    }

    // ==================== 花屏 ====================

    private static void renderGlitch(Matrix4f m, int w, int h, float intensity) {
        long now = System.currentTimeMillis();
        if (now - lastGlitch > 80L || glitchOffsets.length == 0) {
            lastGlitch = now;
            updatePattern(h, intensity);
        }
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        BufferBuilder b = Tesselator.getInstance().getBuilder();
        b.begin(Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        int y = 0;
        int idx = 0;
        while (y < h && idx < glitchOffsets.length) {
            int stripH = glitchHeights[idx];
            int off = glitchOffsets[idx];
            idx++;
            int ey = Math.min(y + stripH, h);
            if (off != 0) {
                int sx = Math.max(0, off);
                int ex = Math.min(w, w + off);
                if (ex > sx) {
                    float a = (0.08F + RAND.nextFloat() * 0.14F) * intensity;
                    float r = 0.85F + RAND.nextFloat() * 0.15F;
                    float g = 0.9F + RAND.nextFloat() * 0.1F;
                    float bl = 0.95F + RAND.nextFloat() * 0.05F;
                    b.vertex(m, sx, y, 0).color(r, g, bl, a).endVertex();
                    b.vertex(m, sx, ey, 0).color(r, g, bl, a).endVertex();
                    b.vertex(m, ex, ey, 0).color(r, g, bl, a * 0.5F).endVertex();
                    b.vertex(m, ex, y, 0).color(r, g, bl, a * 0.5F).endVertex();
                }
            }
            y = ey;
        }
        Tesselator.getInstance().end();
        if (intensity > 0.3F) renderLines(m, w, h, intensity);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.disableBlend();
    }

    private static void renderWhite(Matrix4f m, int w, int h, float alpha) {
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        BufferBuilder b = Tesselator.getInstance().getBuilder();
        b.begin(Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        float a = Mth.clamp(alpha, 0.0F, 1.0F);
        b.vertex(m, 0, 0, 0).color(1, 1, 1, a).endVertex();
        b.vertex(m, 0, h, 0).color(1, 1, 1, a).endVertex();
        b.vertex(m, w, h, 0).color(1, 1, 1, a).endVertex();
        b.vertex(m, w, 0, 0).color(1, 1, 1, a).endVertex();
        Tesselator.getInstance().end();
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.disableBlend();
    }

    private static void renderLines(Matrix4f m, int w, int h, float intensity) {
        BufferBuilder b = Tesselator.getInstance().getBuilder();
        b.begin(Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        int count = (int) (intensity * 18.0F);
        for (int i = 0; i < count; i++) {
            int x = RAND.nextInt(w);
            int lw = 1 + RAND.nextInt(3);
            int ys = RAND.nextInt(h);
            int ye = Math.min(ys + 20 + RAND.nextInt(80), h);
            float a = (0.08F + RAND.nextFloat() * 0.18F) * intensity;
            float r = 0.6F + RAND.nextFloat() * 0.4F;
            float g = 0.7F + RAND.nextFloat() * 0.3F;
            float bl = 0.9F + RAND.nextFloat() * 0.1F;
            b.vertex(m, x, ys, 0).color(r, g, bl, a).endVertex();
            b.vertex(m, x, ye, 0).color(r, g, bl, a).endVertex();
            b.vertex(m, x + lw, ye, 0).color(r, g, bl, a * 0.3F).endVertex();
            b.vertex(m, x + lw, ys, 0).color(r, g, bl, a * 0.3F).endVertex();
        }
        Tesselator.getInstance().end();
    }

    private static void updatePattern(int h, float intensity) {
        int count = (int) (20.0F + intensity * 70.0F);
        glitchOffsets = new int[count];
        glitchHeights = new int[count];
        int total = 0;
        for (int i = 0; i < count; i++) {
            int sh = 2 + RAND.nextInt(13);
            glitchHeights[i] = sh;
            total += sh;
            if (RAND.nextFloat() < intensity * 0.65F) {
                int maxOff = (int) (intensity * 90.0F);
                glitchOffsets[i] = RAND.nextInt(maxOff * 2 + 1) - maxOff;
            } else {
                glitchOffsets[i] = 0;
            }
        }
        if (total > 0) {
            float scale = (float) h / (float) total;
            for (int i = 0; i < count; i++) glitchHeights[i] = Math.max(1, (int) (glitchHeights[i] * scale));
        }
    }
}
