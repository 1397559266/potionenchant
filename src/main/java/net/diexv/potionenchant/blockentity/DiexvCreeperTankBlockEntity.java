package net.diexv.potionenchant.blockentity;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * DiexvCreeperTank —— 苦力怕药水罐方块实体。
 *
 * 特性：
 *  - 药水容量 16（每灌入一瓶药水 +1）
 *  - 混色：每次灌入颜色不同的药水时，与容器当前混色结果做"颜料式"加权混色
 *  - 效果累积：灌入的所有药水效果都保存在容器内；手持空瓶取出时，
 *    得到的药水同时带有容器内全部效果
 *  - 灌入瞬间记录 fillFlash（颜色 + 计时），客户端用于短暂高亮显示本次灌入色
 */
public class DiexvCreeperTankBlockEntity extends BlockEntity {

    public static final int MAX_AMOUNT = 16;

    /** 当前容量 0..16 */
    private int amount = 0;
    /** 当前混色（ARGB 的 RGB 部分，0xRRGGBB） */
    private int color = 0xFFFFFF;
    /** 容器内累积的全部药水效果（同效果合并为较强的一个） */
    private final List<MobEffectInstance> effects = new ArrayList<>();

    // 灌入闪色动画（服务端灌入时设置，客户端 tick 递减，渲染层用于短暂高亮本次灌入色）
    private int fillFlashColor = -1;
    private int fillFlashTicks = 0;

    public DiexvCreeperTankBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.DIEXV_CREEPER_TANK.get(), pos, state);
    }

    // ==================== 读写访问 ====================

    public int getAmount() {
        return amount;
    }

    public int getColor() {
        return color;
    }

    public boolean isEmpty() {
        return amount <= 0;
    }

    /** 导出业务数据（掉落用）：Amount/Color/Effects */
    public net.minecraft.nbt.CompoundTag writeDataTag() {
        net.minecraft.nbt.CompoundTag t = new net.minecraft.nbt.CompoundTag();
        saveAdditional(t);
        return t;
    }

    /** 从物品 NBT 恢复（放置/创造取回） */
    public void readDataTag(net.minecraft.nbt.CompoundTag t) {
        if (t != null) {
            load(t);
        }
    }

    /** 提升罐内所有效果的等级（七彩药水精华）：amplifier + levels（上限 255） */
    public void boostAllEffects(int levels) {
        if (effects.isEmpty() || levels <= 0) return;
        for (int i = 0; i < effects.size(); i++) {
            MobEffectInstance e = effects.get(i);
            int amp = e.getAmplifier() + levels; // 突破 255（上限由大等级 mixin/存档扩展支持）
            effects.set(i, new MobEffectInstance(e.getEffect(), e.getDuration(), amp, e.isAmbient(), e.isVisible()));
        }
        sync();
    }

    /** 外部移除（轨道轰击等）抑制掉落：清空数据并标记不再掉罐 */
    private boolean suppressDrop = false;

    public void clearForExternalRemoval() {
        suppressDrop = true;
        amount = 0;
        color = 0xFFFFFF;
        effects.clear();
    }

    public boolean isSuppressDrop() {
        return suppressDrop;
    }

    public boolean isFull() {
        return amount >= MAX_AMOUNT;
    }

    public int getFillFlashColor() {
        return fillFlashColor;
    }

    public int getFillFlashTicks() {
        return fillFlashTicks;
    }

    public List<MobEffectInstance> getEffects() {
        return effects;
    }

    // ==================== 灌入 / 取出 ====================

    /**
     * 灌入一瓶药水。返回 true 表示成功。
     * 容量 +1；新药水颜色与容器当前颜色做加权混色；效果并入容器。
     */
    public boolean tryFill(Player player, ItemStack potion) {
        if (level == null || potion == null || potion.isEmpty()) {
            return false;
        }
        if (isFull()) {
            return false;
        }
        // 该瓶药水的颜色（本模组 PotionColorHelper 同款：PotionUtils.getColor）
        int incomingColor = PotionUtils.getColor(potion);
        List<MobEffectInstance> incoming = PotionUtils.getMobEffects(potion);

        // 混色：新颜色按 1 单位与容器旧颜色（amount 单位）做加权平均
        if (amount == 0 || incomingColor == 0) {
            this.color = incomingColor != 0 ? incomingColor : 0xFFFFFF;
        } else {
            this.color = mixWeighted(this.color, incomingColor, amount, 1);
        }

        // 效果并入（同效果取 amplifier 更高 / duration 更长）
        for (MobEffectInstance inst : incoming) {
            if (inst == null) {
                continue;
            }
            mergeEffect(inst);
        }

        amount++;

        // 记录本次灌入色（客户端闪色显示）
        fillFlashColor = incomingColor;
        fillFlashTicks = 14;

        sync();
        return true;
    }

    /**
     * 用空瓶取出一瓶药水（带容器内全部效果与当前混色）。返回 true 表示成功。
     */
    public boolean tryExtract(Player player, ItemStack bottle) {
        if (level == null || isEmpty()) {
            return false;
        }
        ItemStack result = new ItemStack(Items.POTION);
        if (!effects.isEmpty()) {
            // 容器内全部效果写入取出的药水
            PotionUtils.setCustomEffects(result, effects);
        }
        // 颜色：药水自定义颜色 tag（1.20.1 PotionUtils 无 setCustomPotionColor）
        result.getOrCreateTag().putInt("CustomPotionColor", color);

        if (!player.addItem(result)) {
            player.drop(result, false);
        }
        // 消耗一个空瓶（取出的药水替代之）
        if (!player.getAbilities().instabuild) {
            bottle.shrink(1);
        }

        amount--;
        if (amount <= 0) {
            amount = 0;
            color = 0xFFFFFF;
            effects.clear();
        }
        sync();
        return true;
    }

    /** 同效果合并：保留 amplifier 高者；amplifier 相同时保留 duration 长者的效果 */
    private void mergeEffect(MobEffectInstance inst) {
        for (int i = 0; i < effects.size(); i++) {
            MobEffectInstance existing = effects.get(i);
            if (existing.getEffect() == inst.getEffect()) {
                if (inst.getAmplifier() > existing.getAmplifier()
                        || (inst.getAmplifier() == existing.getAmplifier()
                        && inst.getDuration() > existing.getDuration())) {
                    effects.set(i, new MobEffectInstance(inst));
                }
                return;
            }
        }
        effects.add(new MobEffectInstance(inst));
    }

    /** 按单位数加权混色（颜料式 RGB 平均） */
    private static int mixWeighted(int oldRgb, int newRgb, int oldUnits, int newUnits) {
        int total = oldUnits + newUnits;
        if (total <= 0) {
            return newRgb;
        }
        int r = (weight(oldRgb, 16) * oldUnits + weight(newRgb, 16) * newUnits) / total;
        int g = (weight(oldRgb, 8) * oldUnits + weight(newRgb, 8) * newUnits) / total;
        int b = (weight(oldRgb, 0) * oldUnits + weight(newRgb, 0) * newUnits) / total;
        return (r << 16) | (g << 8) | b;
    }

    private static int weight(int rgb, int shift) {
        return (rgb >> shift) & 0xFF;
    }

    // ==================== tick（客户端：闪色计时递减） ====================

    public static void tick(Level level, BlockPos pos, BlockState state, DiexvCreeperTankBlockEntity be) {
        if (be.fillFlashTicks > 0) {
            be.fillFlashTicks--;
            if (be.fillFlashTicks == 0) {
                be.fillFlashColor = -1;
            }
        }
    }

    // ==================== NBT ====================

    @Override
    protected void saveAdditional(CompoundTag tag) {
        super.saveAdditional(tag);
        tag.putInt("Amount", amount);
        tag.putInt("Color", color);
        ListTag list = new ListTag();
        for (MobEffectInstance inst : effects) {
            if (inst != null) {
                list.add(inst.save(new CompoundTag()));
            }
        }
        tag.put("Effects", list);
    }

    @Override
    public void load(CompoundTag tag) {
        super.load(tag);
        amount = tag.getInt("Amount");
        color = tag.getInt("Color");
        effects.clear();
        if (tag.contains("Effects", Tag.TAG_LIST)) {
            ListTag list = tag.getList("Effects", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size(); i++) {
                MobEffectInstance inst = MobEffectInstance.load(list.getCompound(i));
                if (inst != null) {
                    effects.add(inst);
                }
            }
        }
        if (amount <= 0) {
            amount = 0;
            color = 0xFFFFFF;
            effects.clear();
        }
    }

    // ==================== 客户端同步 ====================

    private void sync() {
        if (level != null && !level.isClientSide) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    @Override
    public CompoundTag getUpdateTag() {
        return saveWithoutMetadata();
    }

    @Override
    public void handleUpdateTag(CompoundTag tag) {
        load(tag);
    }

    @Nullable
    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    public void onDataPacket(Connection net, ClientboundBlockEntityDataPacket pkt) {
        handleUpdateTag(pkt.getTag());
    }

    /** 判断手持物品是否"可灌入的药水"（非水的普通/滞留/喷溅药水且有效果） */
    public static boolean isFillingPotion(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return stack.getItem() instanceof net.minecraft.world.item.PotionItem
                && !PotionUtils.getMobEffects(stack).isEmpty();
    }
}
