package net.diexv.potionenchant.agent;

import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 复活注入挂载点（agent 侧自包含 helper，被字节码注入引用）。
 *
 * 注入点（全部在方法头）：
 *  - LivingEntity#hurt(DamageSource,F)Z        → onHurt(this, amount)        缓存伤害前血量
 *  - ServerPlayer#die(DamageSource)V           → onDeath(this)==true 则 return   接管伤害致死
 *  - SynchedEntityData#set(accessor,value)     → onDataSet(this,accessor,value) 接管"改血级"秒杀
 *  - Player#remove(RemovalReason)V             → onRemove(this,reason)==true 则 return 接管 /kill 等删除级秒杀
 *  - ServerPlayer#tick()V                      → onPlayerTick(this)           刷新侧路状态注册表
 *  - LivingEntity#tickDeath()V                 → onTickDeath(this)==true 则 return 阻止待复活玩家被清除
 *  - LivingEntity#dropAllDeathLoot(DamageSource)V → onDropLoot(this)==true 则 return 跳过死亡掉落
 *  - PlayerList#respawn(ServerPlayer,boolean)  → onPlayerListRespawn(old, keep) 记录"外部重生"并排队还原
 *  - ServerGamePacketListenerImpl#handleClientCommand(packet)V → onClientCommand(this,packet)==true 则 return
 *
 * 约束：
 *  1. 本类不依赖任何 Minecraft 类型，参数一律 Object；
 *  2. 只使用 JDK 接口（Predicate/BiPredicate/Consumer/BiConsumer）跨类加载器注册回调；
 *  3. 热路径（hurt / set / tick）先用引用比较或 Class 过滤，未命中零分配返回；
 *  4. 注入点运行在原版方法内，任何异常都不得向外抛。
 */
public final class RevivalHook {

    private static volatile Predicate<Object> onDeath;
    private static volatile BiConsumer<Object, Float> onHurt;
    private static volatile BiConsumer<Object, Object> onLethalHealth;
    private static volatile BiPredicate<Object, Object> onRemove;
    private static volatile Consumer<Object> onPlayerTick;
    private static volatile Predicate<Object> onTickDeath;

    private static volatile Object healthAccessor;
    private static volatile Class<?> playerClass;
    /** 掉落拦截：true = 跳过本次死亡掉落（复活药水持有者不该掉东西） */
    private static volatile Predicate<Object> onDropLoot;
    /** 外部重生（原版 PlayerList#respawn 被任何人调用）时的通知回调；返回值会写回 keepEverything 参数 */
    private static volatile java.util.function.BiFunction<Object, Boolean, Boolean> onPlayerListRespawn;
    /** 客户端指令包（PERFORM_RESPAWN）拦截回调：true = 忽略这次重生请求 */
    private static volatile BiPredicate<Object, Object> onClientCommand;

    private RevivalHook() {}

    public static void installClientCommand(BiPredicate<Object, Object> hook) {
        onClientCommand = hook;
    }

    /**
     * 注入点 ServerGamePacketListenerImpl#handleClientCommand(ServerboundClientCommandPacket) 头部：
     *   if (RevivalHook.onClientCommand(this, packet)) return;
     *
     * 为什么必须在这里拦：客户端一旦"玩家已死(health<=0) + showDeathScreen=false"，
     * Minecraft#setScreen(null) 就会自动回 PERFORM_RESPAWN；而服务端每次重生又会让客户端
     * 再次 setScreen(null) → 自己喂自己，实测 20 次/秒的重生风暴。
     * 玩家其实活着（只是血量数据被攻击方压成负数）时，这种请求应当直接忽略。
     */
    public static boolean onClientCommand(Object listener, Object packet) {
        BiPredicate<Object, Object> hook = onClientCommand;
        if (hook == null) {
            return false;
        }
        try {
            return hook.test(listener, packet);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void installPlayerListRespawn(java.util.function.BiFunction<Object, Boolean, Boolean> hook) {
        onPlayerListRespawn = hook;
    }

    /**
     * 注入点 PlayerList#respawn(ServerPlayer,boolean) 头部，**返回值会 ISTORE 回 keepEverything 参数**：
     *   boolean keep = RevivalHook.onPlayerListRespawn(old, keep);
     *
     * 关键：这个方法**任何人都能调用**（客户端 PERFORM_RESPAWN 包、原版死亡、别的 mod）。
     * 一旦它对一个"有复活能力"的玩家执行，原版会造一个空背包、重生点坐标、-180° 视角的新玩家，
     * 把玩家状态整个冲掉（实测 1.3s 后触发，随后 addPlayer 撞 UUID 直接 NPE）。
     * 这里做两件事：
     *  1) 通知管理器记录快照 + 标记"外部重生进行中"，下一 tick 把状态灌回新玩家；
     *  2) 把 keepEverything 强制改成 true —— 让原版自己保留背包/经验/饥饿/末影箱，
     *     并且让 Forge PlayerEvent.Clone(wasDeath=false)，别的 mod 不会按"真死亡"清数据。
     */
    public static boolean onPlayerListRespawn(Object oldPlayer, boolean keepEverything) {
        java.util.function.BiFunction<Object, Boolean, Boolean> hook = onPlayerListRespawn;
        if (hook == null) {
            return keepEverything;
        }
        try {
            Boolean result = hook.apply(oldPlayer, keepEverything);
            return result != null ? result : keepEverything;
        } catch (Throwable t) {
            return keepEverything;
        }
    }

    public static void install(Predicate<Object> hook) {
        onDeath = hook;
    }

    public static void installDropLoot(Predicate<Object> hook) {
        onDropLoot = hook;
    }

    /** 注入点 LivingEntity#dropAllDeathLoot 头部：true = 跳过掉落 */
    public static boolean onDropLoot(Object entity) {
        Predicate<Object> hook = onDropLoot;
        if (hook == null) {
            return false;
        }
        try {
            return hook.test(entity);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void installHurt(BiConsumer<Object, Float> hook) {
        onHurt = hook;
    }

    public static void installLethalHealth(BiConsumer<Object, Object> hook) {
        onLethalHealth = hook;
    }

    public static void installRemove(BiPredicate<Object, Object> hook) {
        onRemove = hook;
    }

    public static void installPlayerTick(Consumer<Object> hook) {
        onPlayerTick = hook;
    }

    public static void installTickDeath(Predicate<Object> hook) {
        onTickDeath = hook;
    }

    public static void setHealthAccessor(Object accessor) {
        healthAccessor = accessor;
    }

    public static void setPlayerClass(Class<?> clazz) {
        playerClass = clazz;
    }

    /** 注入点 ServerPlayer#die 头部：true = 已接管，调用方应立即 return */
    public static boolean onDeath(Object serverPlayer) {
        Predicate<Object> hook = onDeath;
        if (hook == null) {
            return false;
        }
        try {
            return hook.test(serverPlayer);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 注入点 LivingEntity#hurt 头部 */
    public static void onHurt(Object entity, float amount) {
        BiConsumer<Object, Float> hook = onHurt;
        if (hook == null) {
            return;
        }
        Class<?> pc = playerClass;
        if (pc == null || !pc.isInstance(entity)) {
            return;
        }
        try {
            hook.accept(entity, amount);
        } catch (Throwable t) {
            // 忽略
        }
    }

    /** 注入点 SynchedEntityData#set 头部：血量被写入 <= 0 */
    public static void onDataSet(Object synched, Object accessor, Object value) {
        BiConsumer<Object, Object> hook = onLethalHealth;
        if (hook == null) {
            return;
        }
        if (accessor != healthAccessor) {
            return;
        }
        if (!(value instanceof Float f) || f > 0.0F) {
            return;
        }
        try {
            hook.accept(synched, value);
        } catch (Throwable t) {
            // 忽略
        }
    }

    /** 注入点 Player#remove(RemovalReason) 头部：true = 取消删除（/kill 等删除级秒杀） */
    public static boolean onRemove(Object player, Object reason) {
        BiPredicate<Object, Object> hook = onRemove;
        if (hook == null) {
            return false;
        }
        try {
            return hook.test(player, reason);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 注入点 ServerPlayer#tick 头部：刷新侧路状态注册表 */
    public static void onPlayerTick(Object player) {
        Consumer<Object> hook = onPlayerTick;
        if (hook == null) {
            return;
        }
        try {
            hook.accept(player);
        } catch (Throwable t) {
            // 忽略
        }
    }

    /** 注入点 LivingEntity#tickDeath 头部：true = 跳过本次死亡计时（待复活玩家不被清除） */
    public static boolean onTickDeath(Object entity) {
        Predicate<Object> hook = onTickDeath;
        if (hook == null) {
            return false;
        }
        try {
            return hook.test(entity);
        } catch (Throwable t) {
            return false;
        }
    }
}
