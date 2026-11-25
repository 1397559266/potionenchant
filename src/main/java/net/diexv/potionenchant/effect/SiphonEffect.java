package net.diexv.potionenchant.effect;

import net.diexv.potionenchant.EffectRegistry;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodData;
import net.minecraftforge.event.entity.living.LivingDamageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.diexv.potionenchant.config.values.EffectConfigValues;
import net.minecraftforge.fml.common.Mod;

@Mod.EventBusSubscriber
public class SiphonEffect extends MobEffect {

    public SiphonEffect() {
        super(MobEffectCategory.BENEFICIAL, 0x00008B);
    }

    @SubscribeEvent
    public static void onLivingDamage(LivingDamageEvent event) {
        // 只在服务端结算：伤害事件双端都会触发，客户端执行这些改数值/回血逻辑只会产生
        // "幽灵数值"（本地血量、伤害跳字与服务器不一致），服务端才是权威。
        if (event.getEntity().level().isClientSide()) {
            return;
        }        if (event.getSource().getEntity() instanceof LivingEntity attacker) {
            if (!attacker.hasEffect(EffectRegistry.SIPHON.get())) return;

            int amplifier = attacker.getEffect(EffectRegistry.SIPHON.get()).getAmplifier();

            // Use target''s actual health loss (capped at remaining health, not overkill)
            float damage = event.getAmount();
            float targetHealth = event.getEntity().getHealth();
            float actualDamage = Math.min(damage, targetHealth);

            if (actualDamage <= 0) return;

            // Lifesteal: 5% base + 5% per level
            float lifeStealPercent = (float)(double)EffectConfigValues.CONFIG.siphonLifestealBase.get() + (amplifier * (float)(double)EffectConfigValues.CONFIG.siphonLifestealPerLevel.get());
            float lifeStealAmount = actualDamage * lifeStealPercent;

            // Heal attacker
            attacker.heal(lifeStealAmount);

            // Player bonus: food + XP
            if (attacker instanceof Player player) {
                FoodData foodData = player.getFoodData();
                if (foodData.getFoodLevel() < 20) {
                    foodData.eat((int) lifeStealAmount, lifeStealAmount * 0.05f);
                } else {
                    float newSat = foodData.getSaturationLevel() + lifeStealAmount;
                    foodData.setSaturation(Math.min(newSat, 20.0F));
                }
                int expAmount = (int) (actualDamage * (0.1 + amplifier * 0.1));
                player.giveExperiencePoints(expAmount);
            }
        }
    }
}
