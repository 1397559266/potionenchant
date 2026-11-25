package net.diexv.potionenchant.event;

import net.diexv.potionenchant.PotionEnchantMod;
import net.diexv.potionenchant.util.RevivalManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * 重生系统的 Forge 事件兜底（不进入 Curios 依赖，保证 Curios 缺席时也能加载）。
 *
 * <p>主路径是 agent 注入 {@code ServerPlayer#die}。在部分整合包里，别的模组
 * （例如神秘遗物）对 {@code LivingEntity} 的 Mixin 会和字节码注入争抢同一个类，
 * 导致 die 注入没有生效；此时原版死亡会照常执行：
 * <ul>
 *   <li>Curios 的 {@code LivingDropsEvent} 处理器会把饰品从槽位清掉并掉到地上；</li>
 *   <li>神秘遗物的 {@code LivingDeathEvent} 处理器会把卷轴/七咒等物品变成永久掉落物。</li>
 * </ul>
 *
 * <p>这里在任何死亡掉落/其他模组死亡处理之前（HIGHEST）接管有重生能力的玩家：
 * 抓一份死亡瞬间的快照（含 Curios 独立快照），取消死亡事件，再由
 * {@link RevivalManager} 排队的真重生流程把玩家原样恢复。
 * 如果 die 注入正常，这个处理器根本不会被调用（注入在事件之前已经 return）。
 */
@Mod.EventBusSubscriber(modid = PotionEnchantMod.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE,
        value = {net.minecraftforge.api.distmarker.Dist.CLIENT, net.minecraftforge.api.distmarker.Dist.DEDICATED_SERVER})
public final class RevivalCompatibilityHandler {

    private RevivalCompatibilityHandler() {}

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onLivingDeath(LivingDeathEvent event) {
        if (event.isCanceled()) {
            return;
        }
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        if (player.level().isClientSide()) {
            return;
        }
        if (RevivalManager.handleForgeDeath(player)) {
            event.setCanceled(true);
        }
    }
}
