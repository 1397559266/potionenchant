package net.diexv.potionenchant.agent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * agent 自包含的"目标归零"状态与 helper（bootstrap 可见，被字节码注入引用）。
 *
 * 平移自 DiexvSword V6 的"百分比伤害 redefine"实现（DiexvAgent）：
 * SynchedEntityData.set 方法头注入三段逻辑，调用本类三个 helper——
 *  - shouldApplyPercentageDamage(synched)：目标实体判定
 *  - getEntityDamageAmount(synched)：返回 Float.MAX_VALUE——伤害无穷大，
 *    注入的 value = max(value - MAX, 0) 必然归 0
 *  - consumePercentageDamage(synched)：无操作（目标已归零）
 *
 * 参数用 Object（agent 不编译依赖 Minecraft 类；SynchedEntityData 实例是 Object 子类，
 * 注入描述符与运行时栈类型兼容）。主模组通过反射桥 DiexvSwordAgentBridge 把目标
 * UUID 加入本集合。
 */
public final class DiexvSwordZeroState {

    private static final Set<UUID> TARGETS = ConcurrentHashMap.newKeySet();

    private DiexvSwordZeroState() {}

    // ==================== 目标集合 ====================

    /** 主模组反射桥调用：标记目标（静默，不打印日志避免刷屏） */
    public static void add(UUID uuid) {
        if (uuid != null) {
            TARGETS.add(uuid);
        }
    }

    /** 主模组反射桥调用：取消标记 */
    public static void remove(UUID uuid) {
        if (uuid != null) {
            TARGETS.remove(uuid);
        }
    }

    // ==================== 百分比伤害 redefine 的三个 helper（V6 结构，语义=目标归零） ====================

    /**
     * 注入代码调用（SynchedEntityData.set 方法头）：是否对当前数据项应用"归零"（目标实体）。
     *
     * 本方法运行在被字节码注入的原版热路径（SynchedEntityData.set / setHealth 等）上，
     * 任何异常都会打断其它模组的实体创建与数据同步，因此必须自兜底：
     * 无标记目标时零开销放行，异常时一律按"非目标"处理（绝不向外抛）。
     */
    public static boolean shouldApplyPercentageDamage(Object synched) {
        if (TARGETS.isEmpty()) return false;
        try {
            return isTargetEntity(entityOf(synched));
        } catch (Throwable t) {
            return false;
        }
    }


    // ==================== 内部反射（双名 + 缓存） ====================

    private static final ConcurrentHashMap<Class<?>, Field> ENTITY_FIELDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, Method> UUID_METHODS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, UUID> UUID_CACHE = new ConcurrentHashMap<>();

    /**
     * SynchedEntityData 中持有实体的字段：entity / f_135344_（dev / prod）。
     *
     * 两个必须遵守的通用约束（历史事故：曾导致使用自定义实体数据子类的模组无法生成生物）：
     *  1. 该字段声明在父类 SynchedEntityData 上，而任何模组都可能把实体数据替换成
     *     SynchedEntityData 的任意子类实例，因此必须沿父类链查找，
     *     不能用 getDeclaredField 只看本类（子类未声明该字段时查找必然失败）；
     *  2. ConcurrentHashMap 不接受 null value，查找失败时不得写缓存，
     *     否则 put(null) 会抛 NPE 并顺着注入点打断原版方法（本次崩溃点）。
     */
    private static Object entityOf(Object synched) {
        if (synched == null) return null;
        Class<?> c = synched.getClass();
        Field f = ENTITY_FIELDS.get(c);
        if (f == null) {
            f = findField(c, "entity", "f_135344_");
            if (f != null) {
                ENTITY_FIELDS.put(c, f);
            }
        }
        if (f == null) return null;
        try {
            return f.get(synched);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isTargetEntity(Object entity) {
        if (entity == null) return false;
        // 快速路径：无任何标记目标 -> 零开销直接返回
        if (TARGETS.isEmpty()) return false;
        // UUID 判定（服务端/客户端实体的 UUID 一致，跨端可靠）；实例->UUID 缓存（无锁）
        UUID uuid = UUID_CACHE.get(entity);
        if (uuid == null) {
            uuid = uuidOf(entity);
            if (uuid != null) {
                UUID_CACHE.put(entity, uuid);
            }
        }
        return uuid != null && TARGETS.contains(uuid);
    }

    /** Entity.getUUID()：getUUID / m_20148_（dev / prod）；查找失败不写缓存（CHM 不允许 null） */
    private static UUID uuidOf(Object entity) {
        Class<?> c = entity.getClass();
        Method m = UUID_METHODS.get(c);
        if (m == null) {
            m = findMethod(c, "getUUID", "m_20148_");
            if (m != null) {
                UUID_METHODS.put(c, m);
            }
        }
        if (m == null) return null;
        try {
            return (UUID) m.invoke(entity);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 沿父类链查找字段（兼容 SynchedEntityData 的自定义子类实例） */
    private static Field findField(Class<?> c, String mojang, String srg) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(mojang);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // 继续尝试 SRG 名
            }
            try {
                Field f = k.getDeclaredField(srg);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // 继续沿父类链查找
            }
        }
        return null;
    }

    /** 查找方法：public 优先，再沿父类链找 declared（兼容非 public 覆写） */
    private static Method findMethod(Class<?> c, String mojang, String srg) {
        try {
            return c.getMethod(mojang);
        } catch (NoSuchMethodException ignored) {
            // 继续
        }
        try {
            return c.getMethod(srg);
        } catch (NoSuchMethodException ignored) {
            // 继续
        }
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                Method m = k.getDeclaredMethod(mojang);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // 继续
            }
            try {
                Method m = k.getDeclaredMethod(srg);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // 继续
            }
        }
        return null;
    }
}