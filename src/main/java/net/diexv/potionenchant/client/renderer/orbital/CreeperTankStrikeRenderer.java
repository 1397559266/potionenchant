package net.diexv.potionenchant.client.renderer.orbital;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import net.diexv.potionenchant.SkyRender.client.shader.AvaritiaShaders;
import net.diexv.potionenchant.client.renderer.gl.PolygonRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.joml.Matrix4f;

/**
 * 轨道轰击渲染 —— 照 DiexvSwordV6 OrbitalStrikeRenderer 原样移植：
 *  - 计时使用统一墙钟 AvaritiaShaders.cosmicTimeTicks()（20 单位/秒、暂停也继续走，与着色器/GL 粒子同一时钟）
 *  - 光柱六层 + 底部flare + 蓄力9.4s/收缩0.2s/白屏/余晖，与参考一致
 *  - 光柱/余晖颜色改为触发时传入的罐内药水色（保留白色核心）
 */
@OnlyIn(Dist.CLIENT)
public class CreeperTankStrikeRenderer {
    private static final List<StrikeData> activeStrikes = new ArrayList();
    private static final RandomSource RANDOM = RandomSource.create();
    public static final float GROW_DURATION = 9.4F;
    public static final float CONTRACT_DURATION = 0.2F;
    public static final float WHITE_DURATION = 1.0F;
    public static final float FADE_DURATION = 9.0F;
    public static final float AFTERGLOW_DURATION = 10.0F;
    public static final float AFTERGLOW_FADE_START = 7.0F;
    public static final float MAX_BEAM_THICKNESS = 4.0F;
    public static final float MIN_BEAM_THICKNESS = 0.15F;
    public static final float BEAM_TOP_Y = 400.0F;
    public static final int BEAM_CYLINDER_SEGMENTS = 8;
    private static final float HALF_SQRT_3 = (float) (Math.sqrt(3.0) / 2.0);

    private CreeperTankStrikeRenderer() {
    }

    private static float currentTickTime() {
        return AvaritiaShaders.cosmicTimeTicks();
    }

    private static long currentTickMillis() {
        return AvaritiaShaders.cosmicTimeMillis();
    }

    public static void trigger(Vec3 groundPos, int rgb) {
        activeStrikes.add(new StrikeData(groundPos, currentTickTime(), rgb));
    }

    public static boolean isActive() {
        return !activeStrikes.isEmpty();
    }

    public static float getScreenEffectIntensity() {
        float max = 0.0F;
        for (StrikeData strike : activeStrikes) {
            float elapsed = strike.getElapsed();
            if (elapsed <= GROW_DURATION) {
                float beamProgress = Mth.clamp(elapsed / GROW_DURATION, 0.0F, 1.0F);
                float intensity = beamProgress * beamProgress;
                if (intensity > max) {
                    max = intensity;
                }
            }
        }
        return max;
    }

    public static float getWhiteScreenAlpha() {
        float max = 0.0F;
        for (StrikeData strike : activeStrikes) {
            float alpha = strike.getWhiteScreenAlpha();
            if (alpha > max) {
                max = alpha;
            }
        }
        return max;
    }

    public static void render(PoseStack poseStack, MultiBufferSource.BufferSource bufferSource, float partialTick) {
        Iterator<StrikeData> it = activeStrikes.iterator();
        while (it.hasNext()) {
            StrikeData strike = it.next();
            float elapsed = strike.getElapsed();
            float totalDuration = 19.599998F;
            if (elapsed > totalDuration) {
                it.remove();
            } else {
                long now = currentTickMillis();
                if (elapsed <= 9.599999F) {
                    renderBeam(poseStack, bufferSource, strike, elapsed, now);
                }
                if (elapsed >= 9.599999F) {
                    renderAfterglow(poseStack, bufferSource, strike, elapsed, now);
                }
            }
        }
    }

    private static void renderBeam(PoseStack poseStack, MultiBufferSource.BufferSource bufferSource, StrikeData strike, float elapsed, long now) {
        VertexConsumer consumer = bufferSource.getBuffer(PolygonRenderer.RenderTypes.UNLIT_ADDITIVE);
        Matrix4f matrix = poseStack.last().pose();
        float beamProgress = Mth.clamp(elapsed / 9.4F, 0.0F, 1.0F);
        float thickness;
        float brightness;
        if (elapsed <= 9.4F) {
            thickness = 0.15F + beamProgress * 3.85F;
            brightness = 0.5F + beamProgress * 0.5F;
        } else {
            float contractProgress = Mth.clamp((elapsed - 9.4F) / 0.2F, 0.0F, 1.0F);
            thickness = 4.0F * (1.0F - contractProgress * 0.95F);
            brightness = (1.0F - contractProgress) * 0.7F;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameRenderer.getMainCamera() != null) {
            Vec3 strikePos = strike.groundPos;
            float bottomY = (float) strikePos.y;
            float topY = 400.0F;
            float cx = (float) strikePos.x;
            float cz = (float) strikePos.z;
            float pulseSlow = 0.85F + 0.15F * Mth.sin((float) (now % 1500L) / 1500.0F * (float) Math.PI * 2.0F);
            float pulseFast = 0.9F + 0.1F * Mth.sin((float) (now % 300L) / 300.0F * (float) Math.PI * 2.0F);
            float[] c = strike.rgb();
            // 颜色：外层淡 → 向内渐浓 → 亮白核（原参考为蓝白，现换为罐内药水色系）
            layer(matrix, consumer, cx, cz, thickness * 5.5F, bottomY, c, 0.25F, 0.1F * brightness * pulseSlow);
            layer(matrix, consumer, cx, cz, thickness * 3.5F, bottomY, c, 0.42F, 0.22F * brightness * pulseSlow);
            layer(matrix, consumer, cx, cz, thickness * 2.0F, bottomY, c, 0.62F, 0.45F * brightness * pulseFast);
            layer(matrix, consumer, cx, cz, thickness * 1.1F, bottomY, c, 0.85F, 0.7F * brightness * pulseFast);
            layer(matrix, consumer, cx, cz, thickness * 0.5F, bottomY, c, 1.0F, 0.88F * brightness * pulseFast);
            whiteCore(matrix, consumer, cx, cz, thickness * 0.22F, bottomY, 0.95F * brightness * pulseFast);
            renderBottomFlare(matrix, consumer, cx, bottomY, cz, thickness * 4.5F, brightness, now, mc);
        }
    }

    /** tintMix=1 纯药水色、=0 白 */
    private static float tint(float component, float tintMix) {
        return 1.0F + (component - 1.0F) * tintMix;
    }

    private static void layer(Matrix4f matrix, VertexConsumer consumer, float cx, float cz, float width, float bottomY,
                              float[] col, float tintMix, float a) {
        if (a < 0.003F) return;
        float r = tint(col[0], tintMix), g = tint(col[1], tintMix), b = tint(col[2], tintMix);
        float hw = width * 0.5F;
        float topMul = 0.15F;
        float topAlpha = a * 0.15F;
        for (int i = 0; i < BEAM_CYLINDER_SEGMENTS; i++) {
            float angle1 = (float) i / BEAM_CYLINDER_SEGMENTS * Mth.TWO_PI;
            float angle2 = (float) (i + 1) / BEAM_CYLINDER_SEGMENTS * Mth.TWO_PI;
            float cos1 = Mth.cos(angle1), sin1 = Mth.sin(angle1);
            float cos2 = Mth.cos(angle2), sin2 = Mth.sin(angle2);
            float bx1 = cx + cos1 * hw, bz1 = cz + sin1 * hw;
            float bx2 = cx + cos2 * hw, bz2 = cz + sin2 * hw;
            float tx1 = cx + cos1 * hw * topMul, tz1 = cz + sin1 * hw * topMul;
            float tx2 = cx + cos2 * hw * topMul, tz2 = cz + sin2 * hw * topMul;
            consumer.vertex(matrix, bx1, bottomY, bz1).color(r, g, b, a).endVertex();
            consumer.vertex(matrix, bx2, bottomY, bz2).color(r, g, b, a).endVertex();
            consumer.vertex(matrix, tx2, 400.0F, tz2).color(r, g, b, topAlpha).endVertex();
            consumer.vertex(matrix, tx1, 400.0F, tz1).color(r, g, b, topAlpha).endVertex();
        }
    }

    /** 白色核心（最内层） */
    private static void whiteCore(Matrix4f matrix, VertexConsumer consumer, float cx, float cz, float width, float bottomY, float a) {
        if (a < 0.003F) return;
        float hw = width * 0.5F;
        for (int i = 0; i < BEAM_CYLINDER_SEGMENTS; i++) {
            float angle1 = (float) i / BEAM_CYLINDER_SEGMENTS * Mth.TWO_PI;
            float angle2 = (float) (i + 1) / BEAM_CYLINDER_SEGMENTS * Mth.TWO_PI;
            float cos1 = Mth.cos(angle1), sin1 = Mth.sin(angle1);
            float cos2 = Mth.cos(angle2), sin2 = Mth.sin(angle2);
            float bx1 = cx + cos1 * hw, bz1 = cz + sin1 * hw;
            float bx2 = cx + cos2 * hw, bz2 = cz + sin2 * hw;
            float tx1 = cx + cos1 * hw * 0.15F, tz1 = cz + sin1 * hw * 0.15F;
            float tx2 = cx + cos2 * hw * 0.15F, tz2 = cz + sin2 * hw * 0.15F;
            consumer.vertex(matrix, bx1, bottomY, bz1).color(1f, 1f, 1f, a).endVertex();
            consumer.vertex(matrix, bx2, bottomY, bz2).color(1f, 1f, 1f, a).endVertex();
            consumer.vertex(matrix, tx2, 400.0F, tz2).color(1f, 1f, 1f, a * 0.15F).endVertex();
            consumer.vertex(matrix, tx1, 400.0F, tz1).color(1f, 1f, 1f, a * 0.15F).endVertex();
        }
    }

    private static void renderBottomFlare(Matrix4f matrix, VertexConsumer builder, float cx, float cy, float cz, float size, float brightness, long now, Minecraft mc) {
        Vec3 cameraPos = mc.gameRenderer.getMainCamera().getPosition();
        float pulse = 0.7F + 0.3F * Mth.sin((float) (now % 500L) / 500.0F * (float) Math.PI * 2.0F);
        float a = 0.9F * brightness * pulse;
        float dx = (float) (cameraPos.x - (double) cx);
        float dz = (float) (cameraPos.z - (double) cz);
        float dist = (float) Math.sqrt((double) (dx * dx + dz * dz));
        if (dist < 1.0E-4F) {
            dx = 1.0F;
            dz = 0.0F;
            dist = 1.0F;
        }
        dx /= dist;
        dz /= dist;
        float[][] layers = new float[][]{{size * 1.0F, a * 0.3F}, {size * 0.6F, a * 0.5F}, {size * 0.3F, a * 0.8F}, {size * 0.1F, a * 0.95F}};
        for (float[] layer : layers) {
            float layerSize = layer[0];
            float layerAlpha = layer[1];
            float lrx = -dz * layerSize;
            float lrz = dx * layerSize;
            builder.vertex(matrix, cx - lrx, cy, cz - lrz).color(1.0F, 1.0F, 1.0F, layerAlpha).endVertex();
            builder.vertex(matrix, cx + lrx, cy, cz + lrz).color(1.0F, 1.0F, 1.0F, layerAlpha).endVertex();
            builder.vertex(matrix, cx + lrx, cy + 0.05F, cz + lrz).color(1.0F, 1.0F, 1.0F, layerAlpha * 0.3F).endVertex();
            builder.vertex(matrix, cx - lrx, cy + 0.05F, cz - lrz).color(1.0F, 1.0F, 1.0F, layerAlpha * 0.3F).endVertex();
        }
    }

    private static void renderAfterglow(PoseStack poseStack, MultiBufferSource.BufferSource bufferSource, StrikeData strike, float elapsed, long now) {
        float afterglowStart = 9.599999F;
        float afterglowElapsed = elapsed - afterglowStart;
        if (afterglowElapsed >= 10.0F) return;
        float alpha;
        if (afterglowElapsed <= 7.0F) {
            alpha = 1.0F;
        } else {
            float fadeProgress = (afterglowElapsed - 7.0F) / 3.0F;
            alpha = 1.0F - Mth.clamp(fadeProgress, 0.0F, 1.0F);
        }
        if (alpha < 0.005F) return;
        Vec3 strikePos = strike.groundPos;
        float cx = (float) strikePos.x;
        float cy = (float) strikePos.y;
        float cz = (float) strikePos.z;
        float[] col = strike.rgb();
        float r = tint(col[0], 0.6F), g = tint(col[1], 0.6F), b = tint(col[2], 0.6F);
        poseStack.pushPose();
        poseStack.translate((double) cx, (double) cy, (double) cz);
        float f5 = Mth.clamp(afterglowElapsed / 10.0F, 0.0F, 1.0F);
        float f7 = Math.min(f5 > 0.8F ? (f5 - 0.8F) / 0.2F : 0.0F, 1.0F);
        RandomSource randomsource = RandomSource.create(432L);
        VertexConsumer vertexconsumer2 = bufferSource.getBuffer(PolygonRenderer.RenderTypes.UNLIT_ADDITIVE);
        for (int i = 0; (float) i < (f5 + f5 * f5) / 2.0F * 60.0F; ++i) {
            poseStack.mulPose(Axis.XP.rotationDegrees(randomsource.nextFloat() * 360.0F));
            poseStack.mulPose(Axis.YP.rotationDegrees(randomsource.nextFloat() * 360.0F));
            poseStack.mulPose(Axis.ZP.rotationDegrees(randomsource.nextFloat() * 360.0F));
            poseStack.mulPose(Axis.XP.rotationDegrees(randomsource.nextFloat() * 360.0F));
            poseStack.mulPose(Axis.YP.rotationDegrees(randomsource.nextFloat() * 360.0F));
            poseStack.mulPose(Axis.ZP.rotationDegrees(randomsource.nextFloat() * 360.0F + f5 * 90.0F));
            float f3 = (randomsource.nextFloat() * 20.0F + 5.0F + f7 * 10.0F) * 10.0F;
            float f4 = (randomsource.nextFloat() * 2.0F + 1.0F + f7 * 2.0F) * 10.0F;
            Matrix4f matrix4f = poseStack.last().pose();
            int j = (int) (255.0F * (1.0F - f7));
            vertex01(vertexconsumer2, matrix4f, j);
            vertex2(vertexconsumer2, matrix4f, f3, f4, r, g, b);
            vertex3(vertexconsumer2, matrix4f, f3, f4, r, g, b);
            vertex01(vertexconsumer2, matrix4f, j);
            vertex3(vertexconsumer2, matrix4f, f3, f4, r, g, b);
            vertex4(vertexconsumer2, matrix4f, f3, f4, r, g, b);
            vertex01(vertexconsumer2, matrix4f, j);
            vertex4(vertexconsumer2, matrix4f, f3, f4, r, g, b);
            vertex2(vertexconsumer2, matrix4f, f3, f4, r, g, b);
        }
        poseStack.popPose();
    }

    private static void vertex01(VertexConsumer p_254498_, Matrix4f p_253891_, int p_254278_) {
        p_254498_.vertex(p_253891_, 0.0F, 0.0F, 0.0F).color(255, 255, 255, p_254278_).endVertex();
    }

    private static void vertex2(VertexConsumer p_254956_, Matrix4f p_254053_, float p_253704_, float p_253701_, float r, float g, float b) {
        p_254956_.vertex(p_254053_, -HALF_SQRT_3 * p_253701_, p_253704_, -0.5F * p_253701_).color(r, g, b, 0).endVertex();
    }

    private static void vertex3(VertexConsumer p_254850_, Matrix4f p_254379_, float p_253729_, float p_254030_, float r, float g, float b) {
        p_254850_.vertex(p_254379_, HALF_SQRT_3 * p_254030_, p_253729_, -0.5F * p_254030_).color(r, g, b, 0).endVertex();
    }

    private static void vertex4(VertexConsumer p_254184_, Matrix4f p_254082_, float p_253649_, float p_253694_, float r, float g, float b) {
        p_254184_.vertex(p_254082_, 0.0F, p_253649_, 1.0F * p_253694_).color(r, g, b, 0).endVertex();
    }

    private static class StrikeData {
        final Vec3 groundPos;
        final float startTick;
        final int rgb;

        StrikeData(Vec3 groundPos, float startTick, int rgb) {
            this.groundPos = groundPos;
            this.startTick = startTick;
            this.rgb = rgb;
        }

        float getElapsed() {
            return (CreeperTankStrikeRenderer.currentTickTime() - this.startTick) / 20.0F;
        }

        float getWhiteScreenAlpha() {
            float elapsed = this.getElapsed();
            float contractEnd = 9.599999F;
            float whiteEnd = contractEnd + 1.0F;
            if (elapsed <= contractEnd) {
                return 0.0F;
            } else if (elapsed <= whiteEnd) {
                return 1.0F;
            } else {
                float fadeElapsed = elapsed - whiteEnd;
                return fadeElapsed >= 9.0F ? 0.0F : 1.0F - fadeElapsed / 9.0F;
            }
        }

        float[] rgb() {
            return new float[]{((rgb >> 16) & 0xFF) / 255.0F, ((rgb >> 8) & 0xFF) / 255.0F, (rgb & 0xFF) / 255.0F};
        }
    }
}
