package net.diexv.potionenchant.block;

import net.diexv.potionenchant.blockentity.DiexvCreeperTankBlockEntity;
import net.diexv.potionenchant.blockentity.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * DiexvCreeperTank —— 苦力怕药水罐方块。
 *
 * 外观由 BlockEntityRenderer 渲染（苦力怕模型，贴图 assets/potionenchant/textures/block/diexvcreeper.png）。
 * 放置时正面朝向玩家（FACING = 玩家水平朝向的反方向）。
 * 碰撞箱贴合苦力怕站立轮廓（四条腿 + 身体 + 头）。
 *
 * 交互：
 *  - 手持药水瓶右键：灌入（容量 16，颜色混色，效果累积），播放灌入色粒子
 *  - 手持空瓶右键：取出一瓶带容器内全部效果的药水，播放容器当前色粒子
 */
public class DiexvCreeperTankBlock extends HorizontalDirectionalBlock implements EntityBlock {

    // ===== 碰撞箱（与模型渲染完全同源：以 DiexvCreeperTankBlockEntityRenderer 的渲染数据为准）=====
    // 渲染映射：像素→格 PX = 0.041667（MODEL_SCALE=16/24=0.6667, PX=MODEL_SCALE/16）；
    // 世界坐标（朝北默认朝向）= x: 0.5 - px*PX, y: ROOT_Y(0.917) - py*PX, z: 0.5 + pz*PX
    // 模型部件局部 AABB（像素）：head cube(-4,-8,-4,8,8,8)+offset(0,6,0) → y[-2,6] x[-4,4] z[-4,4]
    //   body cube(-4,0,-2,8,12,4)+offset(0,6,0) → y[6,18] z[-2,2]；腿 cube(±2 偏移) py[16,22]
    // 换算后世界盒（NORTH）：头 y[0.667,1.0] x[0.333,0.667] z[0.333,0.667]；
    //   身体 y[0.167,0.667] x[0.333,0.667] z[0.417,0.583]；腿 y[0,0.25]
    // 渲染另有 Y_OFFSET = 0.0625（模型整体上移 1 方块像素）→ 碰撞 y 同步 +0.0625（头部上界 cap 1.0）
    private static final double YS = 0.0D;
    // 26px 等比（PX=1/26）：头 py[-2,6]→y[0.692,1.0] z[0.346,0.654]；身体 py[6,18]→y[0.231,0.692] z[0.423,0.577]；
    // 腿 py[18,24]→y[0,0.231]；前腿 z[0.269,0.423]、后腿 z[0.577,0.731]，左右腿 x 0.346~0.5 / 0.5~0.654
    private static final double[] HEAD = {0.346, 0.692, 0.346, 0.654, 1.000, 0.654};
    private static final double[] BODY = {0.346, 0.231, 0.423, 0.654, 0.692, 0.577};
    private static final double[] FRONT_LEG_L = {0.346, 0.000, 0.269, 0.500, 0.231, 0.423};
    private static final double[] FRONT_LEG_R = {0.500, 0.000, 0.269, 0.654, 0.231, 0.423};
    private static final double[] BACK_LEG_L = {0.346, 0.000, 0.577, 0.500, 0.231, 0.731};
    private static final double[] BACK_LEG_R = {0.500, 0.000, 0.577, 0.654, 0.231, 0.731};

    public DiexvCreeperTankBlock(Properties p) {
        super(p);
        registerDefaultState(getStateDefinition().any().setValue(FACING, Direction.NORTH));
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING);
    }

    @Nullable
    @Override
    public BlockState getStateForPlacement(BlockPlaceContext context) {
        // 正面朝玩家：FACING = 玩家水平朝向的反方向
        return defaultBlockState().setValue(FACING, context.getHorizontalDirection().getOpposite());
    }

    @Override
    public VoxelShape getShape(BlockState s, BlockGetter l, BlockPos p, CollisionContext c) {
        return shapeFor(s.getValue(FACING));
    }

    /** 按朝向把默认（朝北）模型部件盒旋转后合并 */
    private static VoxelShape shapeFor(Direction facing) {
        return Shapes.or(
                rotateBox(facing, HEAD), rotateBox(facing, BODY),
                rotateBox(facing, FRONT_LEG_L), rotateBox(facing, FRONT_LEG_R),
                rotateBox(facing, BACK_LEG_L), rotateBox(facing, BACK_LEG_R));
    }

    /** 绕方块中心把默认朝北的 AABB 旋转到指定水平朝向（y 不变） */
    private static VoxelShape rotateBox(Direction facing, double[] b) {
        double x0 = b[0], y0 = b[1], z0 = b[2], x1 = b[3], y1 = b[4], z1 = b[5];
        return switch (facing) {
            case EAST -> Shapes.box(1 - z1, y0, x0, 1 - z0, y1, x1);
            case SOUTH -> Shapes.box(1 - x1, y0, 1 - z1, 1 - x0, y1, 1 - z0);
            case WEST -> Shapes.box(z0, y0, 1 - x1, z1, y1, 1 - x0);
            default -> Shapes.box(x0, y0, z0, x1, y1, z1);
        };
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new DiexvCreeperTankBlockEntity(pos, state);
    }

    @Nullable
    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level level, BlockState state, BlockEntityType<T> type) {
        if (type != ModBlockEntities.DIEXV_CREEPER_TANK.get()) {
            return null;
        }
        @SuppressWarnings("unchecked")
        BlockEntityTicker<T> ticker = (BlockEntityTicker<T>) (BlockEntityTicker<DiexvCreeperTankBlockEntity>) DiexvCreeperTankBlockEntity::tick;
        return ticker;
    }

    @Override
    public RenderShape getRenderShape(BlockState state) {
        // 无标准方块模型，外观由 BlockEntityRenderer 渲染（苦力怕模型）
        return RenderShape.INVISIBLE;
    }

    @Override
    public void onRemove(BlockState state, Level level, BlockPos pos, BlockState newState, boolean moved) {
        if (!state.is(newState.getBlock())) {
            // 罐子总是掉落：空罐掉空罐，罐内有药水则带数据（重新放置可恢复）
            BlockEntity raw = level.getBlockEntity(pos);
            if (raw instanceof DiexvCreeperTankBlockEntity tank && !tank.isSuppressDrop()) {
                net.minecraft.world.item.ItemStack st =
                        new net.minecraft.world.item.ItemStack(net.diexv.potionenchant.item.ModItems.DIEXV_CREEPER_TANK.get(), 1);
                if (!tank.isEmpty()) {
                    st.addTagElement("diexv_tank_data", tank.writeDataTag());
                }
                net.minecraft.world.entity.item.ItemEntity ie = new net.minecraft.world.entity.item.ItemEntity(
                        level, pos.getX() + 0.5D, pos.getY() + 0.5D, pos.getZ() + 0.5D, st);
                ie.setDefaultPickUpDelay();
                level.addFreshEntity(ie);
            }
        }
        super.onRemove(state, level, pos, newState, moved);
    }

    @Override
    public InteractionResult use(BlockState state, Level level, BlockPos pos, Player player,
                                 InteractionHand hand, BlockHitResult hit) {
        if (level.isClientSide) {
            return InteractionResult.sidedSuccess(true);
        }
        BlockEntity raw = level.getBlockEntity(pos);
        if (!(raw instanceof DiexvCreeperTankBlockEntity be)) {
            return InteractionResult.PASS;
        }
        ItemStack held = player.getItemInHand(hand);

        if (DiexvCreeperTankBlockEntity.isFillingPotion(held)) {
            // 灌入药水
            if (be.tryFill(player, held)) {
                if (!player.getAbilities().instabuild) {
                    if (held.getCount() > 1) {
                        held.shrink(1);
                        if (!player.addItem(new ItemStack(Items.GLASS_BOTTLE))) {
                            player.drop(new ItemStack(Items.GLASS_BOTTLE), false);
                        }
                    } else {
                        player.setItemInHand(hand, new ItemStack(Items.GLASS_BOTTLE));
                    }
                }
                spawnColorParticles((ServerLevel) level, pos, be.getFillFlashColor());
                return InteractionResult.CONSUME;
            }
            return InteractionResult.PASS; // 已满
        } else if (held.is(Items.GLASS_BOTTLE)) {
            // 取出药水
            int color = be.getColor();
            if (be.tryExtract(player, held)) {
                spawnColorParticles((ServerLevel) level, pos, color);
                return InteractionResult.CONSUME;
            }
            return InteractionResult.PASS; // 空
        } else if (held.is(net.diexv.potionenchant.item.ModItems.RAINBOW_POTION_ESSENCE.get()) && !be.isEmpty()) {
            // 七彩药水精华：罐内所有药水等级 +1，播放酿造台音效
            be.boostAllEffects(1);
            if (!player.getAbilities().instabuild) {
                held.shrink(1);
            }
            spawnColorParticles((ServerLevel) level, pos, 0xFFE97B);
            level.playSound(null, pos, net.minecraft.sounds.SoundEvents.BREWING_STAND_BREW,
                    net.minecraft.sounds.SoundSource.BLOCKS, 1.0F, 1.0F);
            return InteractionResult.CONSUME;
        } else if (held.is(Items.NETHER_STAR) && be.isFull()) {
            // 满罐 + 下界之星：召唤轨道轰击（服务端）
            triggerOrbitalStrike((ServerLevel) level, pos, be.getColor());
            return InteractionResult.CONSUME;
        }
        return InteractionResult.PASS;
    }

    /** 触发轨道轰击：召唤点 = 药水罐方块底部；
     *  192 tick(9.6s, 白屏峰值) 对半径 16 区块(256 格)内实体造成无限伤害；
     *  特效结束后(392 tick ≈ 19.6s) 移除药水罐并原地掉落 code */
    private static void triggerOrbitalStrike(ServerLevel level, BlockPos pos, int color) {
        // 召唤/伤害判定中心 = 方块底部（光柱从罐底升起）
        double cx = pos.getX() + 0.5D;
        double cy = pos.getY();
        double cz = pos.getZ() + 0.5D;
        // 广播给所有客户端（含触发者）：光柱 = 罐内药水色
        net.diexv.potionenchant.network.StrikeNetwork.broadcastStrike(cx, cy, cz, color);
        final double radius = 16.0D * 16.0D; // 半径 16 区块
        final Vec3 center = new Vec3(cx, cy, cz);
        net.diexv.potionenchant.util.TickTaskScheduler.schedule(level.getServer(), 192L, () -> {
            // 半径内所有非玩家生物：无限伤害（kill）
            for (net.minecraft.world.entity.LivingEntity e :
                    level.getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class,
                            new AABB(cx - radius, level.getMinBuildHeight(), cz - radius,
                                    cx + radius, level.getMaxBuildHeight(), cz + radius),
                            e -> !(e instanceof Player))) {
                e.kill();
            }
            // 半径内玩家（非创造/旁观）：魔法无限伤害
            double rr = radius * radius;
            for (net.minecraft.server.level.ServerPlayer p : level.players()) {
                if (!p.isCreative() && !p.isSpectator() && p.distanceToSqr(center) <= rr) {
                    p.hurt(level.damageSources().magic(), Float.MAX_VALUE);
                }
            }
            // 杀伤过后：移除药水罐（先清数据防 onRemove 再掉罐子），原地留下 code 物品
            if (level.getBlockState(pos).getBlock() instanceof DiexvCreeperTankBlock) {
                if (level.getBlockEntity(pos) instanceof DiexvCreeperTankBlockEntity tankBe) {
                    tankBe.clearForExternalRemoval();
                }
                level.removeBlock(pos, false);
                net.minecraft.world.entity.item.ItemEntity code =
                        new net.minecraft.world.entity.item.ItemEntity(level, cx, cy + 0.5D, cz,
                                new ItemStack(net.diexv.potionenchant.item.ModItems.CODE.get()));
                level.addFreshEntity(code);
            }
        });
    }

    /** 在方块上方飘出指定颜色的粒子（显示灌入色 / 容器当前色） */
    private static void spawnColorParticles(ServerLevel level, BlockPos pos, int rgb) {
        double x = pos.getX() + 0.5D;
        double y = pos.getY() + 0.9D;
        double z = pos.getZ() + 0.5D;
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        DustParticleOptions particle = new DustParticleOptions(
                new org.joml.Vector3f(r / 255.0F, g / 255.0F, b / 255.0F), 0.6F);
        level.sendParticles(particle, x, y, z, 12, 0.15D, 0.25D, 0.15D, 0.05D);
    }
}
