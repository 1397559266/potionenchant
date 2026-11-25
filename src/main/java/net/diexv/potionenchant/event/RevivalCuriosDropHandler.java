package net.diexv.potionenchant.event;

import net.diexv.potionenchant.util.RevivalManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import top.theillusivec4.curios.api.event.DropRulesEvent;
import top.theillusivec4.curios.api.type.capability.ICurio;

/**
 * Curios 掉落规则兜底：有重生能力的玩家被任何来源判定死亡时，所有饰品一律保留。
 *
 * <p>Curios 的 {@code handleDrops} 会按 {@link DropRulesEvent#getOverrides()} 的顺序遍历，
 * 後匹配的规则覆盖先匹配的规则；本监听器用 {@link EventPriority#LOWEST} 注册，
 * 因此能覆盖神秘遗物等模组添加的 DESTROY/DEFAULT 规则。
 *
 * <p>这个类只在 Curios 已加载时由 {@code PotionEnchantMod} 手动注册，
 * 避免把 Curios 变成硬依赖。
 */
public final class RevivalCuriosDropHandler {

    public RevivalCuriosDropHandler() {}

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onCurioDropRules(DropRulesEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        if (player.level().isClientSide()) {
            return;
        }
        if (RevivalManager.hasRevivalAbility(player)) {
            // 所有槽位、所有饰品都保留（包括外观槽）
            event.addOverride(stack -> true, ICurio.DropRule.ALWAYS_KEEP);
        }
    }
}
