package net.diexv.potionenchant.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.diexv.potionenchant.SkyRender.client.model.CosmicBakeModel;
import net.diexv.potionenchant.client.compat.oculus.ItemRenderCompatibilityContext;
import net.minecraft.client.renderer.BlockEntityWithoutLevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.extensions.common.IClientItemExtensions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 【GUI 物品渲染接缝】把"代码绘制"的物品模型接进 GUI 路径。
 *
 * <h2>问题</h2>
 * GUI（快捷栏 / 物品栏 / 生存物品栏）的物品绘制链路（对 Forge 映射 jar 里
 * {@code GuiGraphics.renderItem} 字节码逐条核对过）是：
 * <pre>
 *   pose.pushPose()
 *   pose.translate(x + 8, y + 8, 150 + (model.isGui3d() ? guiOffset : 0))
 *   pose.mulPoseMatrix(new Matrix4f().scaling(1, -1, 1))
 *   pose.scale(16, 16, 16)
 *   if (!model.usesBlockLight()) Lighting.setupForFlatItems()
 *   ItemRenderer.render(stack, GUI, false, pose, bufferSource(), 15728880, NO_OVERLAY, model)
 *   flush()
 * </pre>
 * 也就是最终会走到 {@code ItemRenderer.render} —— 正是 Forge 打
 * {@code IClientItemExtensions#getCustomRenderer()} 接缝的那个方法。但在本整合包里这条链路
 * 没能抵达 BEWLR（GUI 上下文里 {@code CosmicBakeModel.renderItem} 从未被调用，诊断日志为空），
 * 于是 {@code CosmicBakeModel.getQuads()} 的"回落到被包裹模型"生效 —— 画出来的是原贴图，
 * 本模组用代码画的体素网格 / 着色器层 / 粒子在 GUI 里全部缺席。
 *
 * <h2>做法</h2>
 * 在 {@code ItemRenderer.render} 的 HEAD，**仅当模型是本模组自己的 {@link CosmicBakeModel}、且
 * {@code ctx == GUI}、且模型 {@code isCustomRenderer()}** 时接管（{@code ci.cancel()} + 自己按同一契约调 BEWLR）。
 * 其余上下文（世界/手持/掉落物/展示框）一律放过，仍走 Forge 官方接缝 —— 与停用前的
 * {@code ItemRendererMixin} 相比，这里只恢复了 GUI 这一条路。
 *
 * <p>必须限定在 {@link CosmicBakeModel}：别的 mod 的自定义模型（如无尽贪婪 {@code HaloBakedModel}）
 * 虽然也报告 {@code isCustomRenderer()==true}，但它们的绘制是它们自己注入在 {@code render} 内部的
 * mixin 完成的；在 HEAD 取消整条方法会把它们一起跳过，表现为"物品在 GUI 里完全不显示"。
 *
 * <p>接管时补的正是 Forge 在 {@code render} 内部做的两步：
 * {@code handleCameraTransforms(...)}（物品 display 变换，{@code CosmicBakeModel.applyTransform} 在此生效）
 * 与 {@code translate(-0.5,-0.5,-0.5)}。GUI 的摆位（上面的 translate/scale/flip）由 {@code GuiGraphics}
 * 已经施加在这只 PoseStack 上，这里不重复；{@code flush()} 也仍由原版方法负责。
 */
@Mixin(ItemRenderer.class)
public abstract class ItemRendererGuiMixin {

    @Inject(method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
            at = @At("HEAD"), cancellable = true)
    private void potionenchant$guiCustomItem(ItemStack stack, ItemDisplayContext ctx, boolean leftHand,
                                             PoseStack pose, MultiBufferSource buffers, int light, int overlay,
                                             BakedModel model, CallbackInfo ci) {
        // 【只接管本模组自己的宇宙模型】其它 mod 的"自定义渲染器"模型（典型：无尽贪婪的
        // HaloBakedModel / PerspectiveModel，同样 isCustomRenderer()==true）并不是靠 Forge 的
        // IClientItemExtensions 接缝画的，而是靠它们自己注入在 ItemRenderer.render 内部的 mixin
        // （Avaritia: @Inject at 第一个 PoseStack.pushPose()，然后调 PerspectiveModel.renderItem）。
        // 在 HEAD 处 ci.cancel() 会把整条方法体连同它们的注入一起跳过，它们的物品就完全不画了。
        if (!(model instanceof CosmicBakeModel)) {
            return;
        }
        // 只接管 GUI；世界/手持/掉落物由 Forge 官方接缝负责，绝不插手
        if (ctx != ItemDisplayContext.GUI || stack.isEmpty() || !model.isCustomRenderer()) {
            return;
        }
        BlockEntityWithoutLevelRenderer bewlr;
        try {
            bewlr = IClientItemExtensions.of(stack).getCustomRenderer();
        } catch (Throwable t) {
            return;
        }
        if (bewlr == null) {
            return;
        }

        ci.cancel();   // 顶掉 Forge 那条（在本包里没走通）的路径，由我们直接调 BEWLR
        ItemRenderCompatibilityContext.beginItemRender(ctx);
        pose.pushPose();
        try {
            // 与 Forge 在 ItemRenderer.render 内部完全相同的契约
            ForgeHooksClient.handleCameraTransforms(pose, model, ctx, false);
            pose.translate(-0.5D, -0.5D, -0.5D);
            // 体素网格 / 着色器层 / 粒子都在 renderByItem 里
            bewlr.renderByItem(stack, ctx, pose, buffers, light, overlay);
        } catch (Throwable t) {
            net.diexv.potionenchant.PotionEnchantMod.LOGGER.error(
                    "[GUI物品渲染] 接管 GUI 渲染失败：{}", stack, t);
        } finally {
            pose.popPose();
            ItemRenderCompatibilityContext.endItemRender();
        }
    }
}
