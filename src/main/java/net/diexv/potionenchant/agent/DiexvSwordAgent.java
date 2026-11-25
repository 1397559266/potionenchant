package net.diexv.potionenchant.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.HashMap;
import java.util.Map;

/**
 * DiexvSword JavaAgent（Attach 动态附加）—— 平移自 DiexvSword V6 DiexvAgent 的
 * "百分比伤害 redefine"实现。
 *
 * 由 DiexvSwordTransformationService（coremod SERVICE 阶段）通过 Attach API 动态附加，
 * Launcher 把 agent jar 追加到 bootstrap 类路径，注入代码引用的 helper
 * （DiexvSwordZeroState）对 SynchedEntityData（Platform 加载）可见。
 *
 * 目标方法：SynchedEntityData#set(EntityDataAccessor, Object)
 *  - 开发环境（official 映射）：方法名 set
 *  - 生产环境（SRG 映射）：方法名 m_135381_
 *  - 描述符在两种映射下完全相同，类名均为 official，匹配逻辑同时覆盖两种情况。
 *
 * 行为（与 V6 等价，语义=目标归零）：
 *  if (DiexvSwordZeroState.shouldApplyPercentageDamage(this) && value instanceof Float) {
 *      float damage = DiexvSwordZeroState.getEntityDamageAmount(this);   // Float.MAX_VALUE
 *      if (damage > 0 && (Float) value > 0) {
 *          value = Float.valueOf(Math.max((Float) value - damage, 0.0f));  // -> 0
 *          DiexvSwordZeroState.consumePercentageDamage(this);
 *      }
 *  }
 *
 * redefine（由 DiexvSword 标记目标触发）：
 *  - 加载期：注册转换器（canRetransform=true），SynchedEntityData 首次加载即注入。
 *  - 运行时（ensureRedefined，剑标记触发）：对已加载的 SynchedEntityData 执行
 *    retransformOrRedefine——SynchedEntityData 已被 mixin 加接口，用 jar 原始字节
 *    redefineClasses 会被 JVM 拒绝，走 retransformClasses（重跑转换器链，幂等防重复）。
 */
public final class DiexvSwordAgent {

    private static final String TAG = "[DiexvSwordAgent]";

    private static final String TARGET_CLASS_INTERNAL = "net/minecraft/network/syncher/SynchedEntityData";

    // 注入代码引用的 agent 自包含 helper 类（bootstrap 可见）
    private static final String UTIL = "net/diexv/potionenchant/agent/DiexvSwordZeroState";

    // 目标方法描述符：official / SRG 下完全一致
    private static final String TARGET_METHOD_DESC =
            "(Lnet/minecraft/network/syncher/EntityDataAccessor;Ljava/lang/Object;)V";

    // ==================== 复活（真死亡 + 真重生）注入目标 ====================

    /** ServerPlayer：死亡入口，注入点在方法头（SRG: m_6667_） */
    private static final String SERVER_PLAYER_CLASS = "net.minecraft.server.level.ServerPlayer";
    private static final String SERVER_PLAYER_INTERNAL = "net/minecraft/server/level/ServerPlayer";
    private static final String DAMAGE_SOURCE_DESC = "Lnet/minecraft/world/damagesource/DamageSource;";
    private static final String DIE_DESC = "(" + DAMAGE_SOURCE_DESC + ")V";

    /** LivingEntity：hurt 头部缓存"伤害结算前的血量"（SRG: m_6469_） */
    private static final String LIVING_ENTITY_CLASS = "net.minecraft.world.entity.LivingEntity";
    private static final String LIVING_ENTITY_INTERNAL = "net/minecraft/world/entity/LivingEntity";
    private static final String HURT_DESC = "(" + DAMAGE_SOURCE_DESC + "F)Z";

    /** Player：remove(RemovalReason) 头部接管删除级秒杀（/kill 走这条链，SRG: m_142687_） */
    private static final String PLAYER_CLASS = "net.minecraft.world.entity.player.Player";
    private static final String PLAYER_INTERNAL = "net/minecraft/world/entity/player/Player";
    private static final String REMOVE_DESC =
            "(Lnet/minecraft/world/entity/Entity$RemovalReason;)V";

    /** 无参方法（ServerPlayer.tick / LivingEntity.tickDeath） */
    private static final String NO_ARG_DESC = "()V";

    /**
     * PlayerList：respawn(ServerPlayer, boolean) 头部（SRG: m_11236_）。
     * 任何人都能调用它（客户端 PERFORM_RESPAWN 包 / 原版死亡 / 别的 mod），
     * 原版会把玩家换成"空背包 + 重生点 + -180°视角"的新对象，必须记录快照以便还原。
     */
    private static final String PLAYER_LIST_CLASS = "net.minecraft.server.players.PlayerList";
    private static final String PLAYER_LIST_INTERNAL = "net/minecraft/server/players/PlayerList";
    private static final String RESPAWN_DESC =
            "(Lnet/minecraft/server/level/ServerPlayer;Z)Lnet/minecraft/server/level/ServerPlayer;";

    /**
     * ServerGamePacketListenerImpl：handleClientCommand(ServerboundClientCommandPacket) 头部（SRG: m_6272_）。
     * 客户端发来的 PERFORM_RESPAWN 请求要能按情况忽略（玩家其实活着时）。
     */
    private static final String PACKET_LISTENER_CLASS =
            "net.minecraft.server.network.ServerGamePacketListenerImpl";
    private static final String PACKET_LISTENER_INTERNAL =
            "net/minecraft/server/network/ServerGamePacketListenerImpl";
    private static final String CLIENT_COMMAND_DESC =
            "(Lnet/minecraft/network/protocol/game/ServerboundClientCommandPacket;)V";


    /** 注入调用的 agent 侧 helper */
    private static final String REVIVAL_HOOK = "net/diexv/potionenchant/agent/RevivalHook";

    private DiexvSwordAgent() {
    }

    // ==================== 入口 ====================

    public static void premain(String agentArgs, Instrumentation inst) {
        System.out.println(TAG + " premain 启动 (args=" + agentArgs + ")");
        install(inst);
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        System.out.println(TAG + " agentmain 启动 (attach 模式, args=" + agentArgs + ")");
        install(inst);
    }

    public static volatile Instrumentation INST;
    private static volatile boolean synchedPatched = false;
    /** ServerPlayer.die 注入是否已生效 */
    private static volatile boolean revivalPatched = false;
    /** LivingEntity.hurt 注入是否已生效 */
    private static volatile boolean hurtPatched = false;
    /** Player.remove 注入是否已生效 */
    private static volatile boolean removePatched = false;
    /** PlayerList.respawn 注入是否已生效 */
    private static volatile boolean respawnPatched = false;
    /** ServerGamePacketListenerImpl.handleClientCommand 注入是否已生效 */
    private static volatile boolean clientCommandPatched = false;

    /**
     * 当前线程正在定义的类：内部名 → 该类本次转换实际拿到的字节码（Mixin/coremod 处理之后的字节码）。
     *
     * <p>为什么必须有这张表：{@code ClassWriter(COMPUTE_FRAMES)} 计算栈帧时会回调
     * {@code getCommonSuperClass}；如果转换 X 的过程中用 {@code Class.forName} 加载
     * “以 X 为父类/父接口”的类型，就等于在 X 还没定义完时再定义一次 X，
     * JVM 会抛 {@code LinkageError: attempted duplicate abstract class definition for X}，
     * 启动阶段无人捕获 → 进程直接死。有了这张表，帧计算就能在加载前判断
     * “这次加载会不会踩到正在定义中的类”，从而改走纯字节码解析。</p>
     *
     * <p>嵌套定义（转换 X 时又加载了 Y）按栈式进出，转换结束后清空并移除 ThreadLocal。</p>
     */
    private static final ThreadLocal<Map<String, byte[]>> IN_FLIGHT = ThreadLocal.withInitial(HashMap::new);

    public static void install(Instrumentation inst) {
        INST = inst;
        // 加载期转换器（canRetransform=true：加载期 + retransform 双通道）
        inst.addTransformer(new java.lang.instrument.ClassFileTransformer() {
            @Override
            public byte[] transform(java.lang.Module module, ClassLoader loader, String className,
                                    Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                                    byte[] classfileBuffer) {
                byte[] out = DiexvSwordAgent.transform(module, loader, className, classBeingRedefined,
                        protectionDomain, classfileBuffer);
                if (out != null) {
                    synchedPatched = true;
                }
                return out;
            }
        }, true);
        System.out.println(TAG + " install 完成（转换器已注册；redefine 由剑标记目标触发）");
    }

    // ==================== DiexvSword 触发的 redefine（V6 sweepLoadedClasses + retransformOrRedefine） ====================

    /** 由剑标记目标时调用：扫描已加载目标类，未注入的走 retransformOrRedefine */
    public static void ensureRedefined() {
        Instrumentation inst = INST;
        if (inst == null) {
            System.out.println(TAG + " ensureRedefined: INST 为空（agent 未附加）");
            return;
        }
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c == null || !inst.isModifiableClass(c)) {
                continue;
            }
            if (isTargetClassName(c.getName()) && !synchedPatched) {
                retransformOrRedefine(inst, c);
            }
        }
    }

    /**
     * V6 retransformOrRedefine：SynchedEntityData 已被 mixin 添加接口，用 jar 原始字节
     * redefineClasses 会报 "attempted to change superclass or interfaces"；
     * retransform 基于当前已插桩字节重跑转换器链（含本 agent 转换器，幂等防重复注入）。
     */
    private static void retransformOrRedefine(Instrumentation inst, Class<?> clazz) {
        try {
            inst.retransformClasses(clazz);
            synchedPatched = true;
            System.out.println(TAG + " 已 retransform " + clazz.getName() + " (DiexvSword 触发)");
        } catch (Throwable t) {
            System.err.println(TAG + " retransform " + clazz.getName() + " 失败: " + t);
            t.printStackTrace();
        }
    }

    private static byte[] readRawClassBytes(Class<?> clazz) {
        String resource = clazz.getName().replace('.', '/') + ".class";
        ClassLoader loader = clazz.getClassLoader();
        try (InputStream in = loader != null
                ? loader.getResourceAsStream(resource)
                : ClassLoader.getSystemResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    // ==================== 转换器 ====================

    private static byte[] transform(java.lang.Module module, ClassLoader loader, String className,
                                    Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                                    byte[] classfileBuffer) {
        if (className == null) {
            return null;
        }
        String internal = className.replace('.', '/');
        // 登记“正在定义中”：帧计算期间 getCommonSuperClass 靠它避免二次定义同一个类
        Map<String, byte[]> inFlight = IN_FLIGHT.get();
        byte[] previous = inFlight.put(internal, classfileBuffer);
        try {
            AgentHierarchy hierarchy = new AgentHierarchy(loader, inFlight);
            byte[] patched = null;
            if (internal.equals(TARGET_CLASS_INTERNAL)) {
                patched = patch(classfileBuffer, hierarchy);
                if (patched != null) {
                    synchedPatched = true;
                }
            } else if (internal.equals(SERVER_PLAYER_INTERNAL)) {
                // die 头部接管死亡 + tick 头部刷新侧路状态注册表
                patched = patchServerPlayer(classfileBuffer, hierarchy);
                if (patched != null) {
                    revivalPatched = true;
                }
            } else if (internal.equals(LIVING_ENTITY_INTERNAL)) {
                // hurt 头部缓存死亡前血量 + tickDeath 头部阻止待复活玩家被清除
                patched = patchLivingEntity(classfileBuffer, hierarchy);
                if (patched != null) {
                    hurtPatched = true;
                }
            } else if (internal.equals(PLAYER_INTERNAL)) {
                // 删除级秒杀：/kill → Entity.kill() → remove(RemovalReason.KILLED)
                patched = patchPlayerRemove(classfileBuffer, hierarchy);
                if (patched != null) {
                    removePatched = true;
                }
            } else if (internal.equals(PLAYER_LIST_INTERNAL)) {
                // 外部重生（客户端 PERFORM_RESPAWN / 原版死亡 / 别的 mod）：记录快照以便还原
                patched = patchPlayerList(classfileBuffer, hierarchy);
                if (patched != null) {
                    respawnPatched = true;
                }
            } else if (internal.equals(PACKET_LISTENER_INTERNAL)) {
                // 客户端 PERFORM_RESPAWN 请求：玩家其实活着时可以忽略，断掉自动重生循环
                patched = patchPacketListener(classfileBuffer, hierarchy);
                if (patched != null) {
                    clientCommandPatched = true;
                }
            }
            if (patched != null) {
                System.out.println(TAG + " 已通过类加载转换器改写 " + className);
            }
            return patched;
        } catch (Throwable t) {
            System.err.println(TAG + " 改写 " + className + " 失败: " + t);
            t.printStackTrace();
            return null;
        } finally {
            if (previous == null) {
                inFlight.remove(internal);
                if (inFlight.isEmpty()) {
                    IN_FLIGHT.remove();
                }
            } else {
                inFlight.put(internal, previous);
            }
        }
    }

    private static boolean isTargetClassName(String className) {
        if (className == null) {
            return false;
        }
        String internal = className.replace('.', '/');
        return internal.equals(TARGET_CLASS_INTERNAL)
                || internal.endsWith("/network/syncher/SynchedEntityData");
    }

    // ==================== ASM 改写（V6 patch + SetMethodPatcher） ====================

    private static byte[] patch(byte[] original, AgentHierarchy hierarchy) {
        // 幂等：目标方法已含 shouldApplyPercentageDamage 调用（之前已注入过）则跳过，
        // 避免 retransform/强制重补时重复注入导致归零逻辑跑两次
        if (isSynchedSetPatched(new ClassReader(original))) {
            return null;
        }
        ClassReader reader = new ClassReader(original);

        // 第一遍：找到目标方法，记录原始 maxLocals，用于挑选空闲局部变量槽
        int originalMaxLocals = findTargetMethodMaxLocals(reader);
        if (originalMaxLocals < 0) {
            System.out.println(TAG + " 未找到目标方法，跳过: " + TARGET_METHOD_DESC);
            return null;
        }

        // 帧计算用的 ClassWriter 统一走 newClassWriter（内部带“不二次定义正在定义中的类”的保护）
        ClassWriter writer = newClassWriter(reader, hierarchy);

        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (TARGET_METHOD_DESC.equals(descriptor) && isTargetMethodName(name)) {
                    return new SetMethodPatcher(delegate, originalMaxLocals);
                }
                return delegate;
            }
        };
        reader.accept(visitor, ClassReader.SKIP_FRAMES);
        return writer.toByteArray();
    }

    private static boolean isTargetMethodName(String name) {
        // official: set ；SRG: m_135381_ ；兼容 func_ 前缀兜底
        return name.equals("set") || name.startsWith("m_") || name.startsWith("func_");
    }

    /** 目标方法体是否已含 DiexvSwordZeroState.shouldApplyPercentageDamage 调用（幂等检测） */
    private static boolean isSynchedSetPatched(ClassReader reader) {
        final boolean[] found = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                if (TARGET_METHOD_DESC.equals(descriptor) && isTargetMethodName(name)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String mname,
                                                    String mdesc, boolean itf) {
                            if (opcode == Opcodes.INVOKESTATIC && owner.equals(UTIL)
                                    && mname.equals("shouldApplyPercentageDamage")) {
                                found[0] = true;
                            }
                        }
                    };
                }
                return null;
            }
        }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        return found[0];
    }

    private static int findTargetMethodMaxLocals(ClassReader reader) {
        int[] holder = {-1};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                if (TARGET_METHOD_DESC.equals(descriptor) && isTargetMethodName(name)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMaxs(int maxStack, int maxLocals) {
                            holder[0] = maxLocals;
                        }
                    };
                }
                return null;
            }
        }, ClassReader.SKIP_FRAMES);
        return holder[0];
    }

    /**
     * 在目标方法开头插入"目标归零"逻辑（直接归 0，无需伤害计算）：
     *  if (shouldApplyPercentageDamage(this) && value instanceof Float) {
     *      value = Float.valueOf(0.0f);   // 目标血量数据直接归零
     *  }
     */
    private static final class SetMethodPatcher extends MethodVisitor {

        private final Label originalCode = new Label();

        SetMethodPatcher(MethodVisitor delegate, int originalMaxLocals) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            emitInterception();
            super.visitLabel(originalCode);
        }

        private void emitInterception() {
            MethodVisitor mv = this;

            // RevivalHook.onDataSet(this, accessor, value);
            // 血量写入收敛点：ASM 改血级秒杀（直接写 DATA_HEALTH_ID / setHealth(0)）不会触发 die()，
            // 但一定经过 SynchedEntityData.set，这里挂上复活兜底。
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, REVIVAL_HOOK, "onDataSet",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", false);

            // if (!DiexvSwordZeroState.shouldApplyPercentageDamage(this)) -> 原逻辑
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "shouldApplyPercentageDamage",
                    "(Ljava/lang/Object;)Z", false);
            mv.visitJumpInsn(Opcodes.IFEQ, originalCode);

            // if (!(value instanceof Float)) -> 原逻辑
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitTypeInsn(Opcodes.INSTANCEOF, "java/lang/Float");
            mv.visitJumpInsn(Opcodes.IFEQ, originalCode);

            // value = Float.valueOf(0.0f);（目标实体血量数据直接归 0）
            mv.visitInsn(Opcodes.FCONST_0);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf",
                    "(F)Ljava/lang/Float;", false);
            mv.visitVarInsn(Opcodes.ASTORE, 2);
        }
    }

    // ==================== 复活注入（ServerPlayer.die / LivingEntity.hurt） ====================

    /**
     * 主模组安装复活挂钩后调用：若 ServerPlayer / LivingEntity 已被加载，
     * 立即 retransform 补上注入（加载期转换器只覆盖之后加载的类）。
     */
    public static void ensureRevivalRedefined() {
        Instrumentation inst = INST;
        if (inst == null) {
            System.out.println(TAG + " ensureRevivalRedefined: INST 为空（agent 未附加）");
            return;
        }
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c == null || !inst.isModifiableClass(c)) {
                continue;
            }
            String name = c.getName();
            if (TARGET_CLASS_INTERNAL.replace('/', '.').equals(name) && !synchedPatched) {
                retransformRevival(inst, c);
            } else if (SERVER_PLAYER_CLASS.equals(name) && !revivalPatched) {
                retransformRevival(inst, c);
            } else if (LIVING_ENTITY_CLASS.equals(name) && !hurtPatched) {
                retransformRevival(inst, c);
            } else if (PLAYER_CLASS.equals(name) && !removePatched) {
                retransformRevival(inst, c);
            } else if (PLAYER_LIST_CLASS.equals(name) && !respawnPatched) {
                retransformRevival(inst, c);
            } else if (PACKET_LISTENER_CLASS.equals(name) && !clientCommandPatched) {
                retransformRevival(inst, c);
            }
        }
    }

    private static void retransformRevival(Instrumentation inst, Class<?> clazz) {
        try {
            inst.retransformClasses(clazz);
            System.out.println(TAG + " 已 retransform " + clazz.getName() + " (复活注入)");
        } catch (Throwable t) {
            System.err.println(TAG + " retransform " + clazz.getName() + " 失败: " + t);
        }
    }

    /**
     * ServerPlayer 注入：
     *   die(DamageSource)V 头部：if (RevivalHook.onDeath(this)) return;     接管伤害致死
     *   tick()V 头部：          RevivalHook.onPlayerTick(this);             刷新侧路状态注册表
     */
    private static byte[] patchServerPlayer(byte[] original, AgentHierarchy hierarchy) {
        ClassReader reader = new ClassReader(original);
        final boolean[] patched = {false};
        ClassWriter writer = newClassWriter(reader, hierarchy);
        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (DIE_DESC.equals(descriptor) && isDieMethodName(name)) {
                    if (!isHookPatched(reader, DIE_DESC, "onDeath")) {
                        patched[0] = true;
                        return new RevivalDiePatcher(mv);
                    }
                } else if (NO_ARG_DESC.equals(descriptor) && isTickMethodName(name)) {
                    if (!isHookPatched(reader, NO_ARG_DESC, "onPlayerTick")) {
                        patched[0] = true;
                        return new RevivalTickPatcher(mv);
                    }
                }
                return mv;
            }
        };
        reader.accept(visitor, ClassReader.SKIP_FRAMES);
        if (!patched[0]) {
            return null;
        }
        return writer.toByteArray();
    }

    /**
     * LivingEntity 注入：
     *   hurt(DamageSource,F)Z 头部：RevivalHook.onHurt(this, amount);         缓存死亡前血量
     *   tickDeath()V 头部：         if (RevivalHook.onTickDeath(this)) return;  阻止待复活玩家被清除
     */
    private static byte[] patchLivingEntity(byte[] original, AgentHierarchy hierarchy) {
        ClassReader reader = new ClassReader(original);
        final boolean[] patched = {false};
        ClassWriter writer = newClassWriter(reader, hierarchy);
        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (HURT_DESC.equals(descriptor) && isHurtMethodName(name)) {
                    if (!isHookPatched(reader, HURT_DESC, "onHurt")) {
                        patched[0] = true;
                        return new RevivalHurtPatcher(mv);
                    }
                } else if (NO_ARG_DESC.equals(descriptor) && isTickDeathMethodName(name)) {
                    if (!isHookPatched(reader, NO_ARG_DESC, "onTickDeath")) {
                        patched[0] = true;
                        return new RevivalTickDeathPatcher(mv);
                    }
                } else if (DIE_DESC.equals(descriptor) && isDropLootMethodName(name)) {
                    // 掉落拦截：复活药水持有者不该掉东西（防"掉落+背包双份"复制）
                    if (!isHookPatched(reader, DIE_DESC, "onDropLoot")) {
                        patched[0] = true;
                        return new RevivalDropLootPatcher(mv);
                    }
                }
                return mv;
            }
        };
        reader.accept(visitor, ClassReader.SKIP_FRAMES);
        if (!patched[0]) {
            return null;
        }
        return writer.toByteArray();
    }

    /**
     * Player.remove(RemovalReason)V 头部注入：
     *   if (RevivalHook.onRemove(this, reason)) return;
     * 覆盖删除级秒杀（/kill 走的就是这条链，完全不经过 hurt/setHealth/die）。
     */
    private static byte[] patchPlayerRemove(byte[] original, AgentHierarchy hierarchy) {
        ClassReader reader = new ClassReader(original);
        if (isHookPatched(reader, REMOVE_DESC, "onRemove")) {
            return null;
        }
        ClassWriter writer = newClassWriter(reader, hierarchy);
        final boolean[] patched = {false};
        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (REMOVE_DESC.equals(descriptor) && isRemoveMethodName(name)) {
                    patched[0] = true;
                    return new RevivalRemovePatcher(mv);
                }
                return mv;
            }
        };
        reader.accept(visitor, ClassReader.SKIP_FRAMES);
        if (!patched[0]) {
            System.out.println(TAG + " 未找到 Player.remove，跳过: " + REMOVE_DESC);
            return null;
        }
        return writer.toByteArray();
    }

    /**
     * PlayerList.respawn(ServerPlayer,boolean) 头部注入（SRG: m_11236_）：
     *   RevivalHook.onPlayerListRespawn(old, keepEverything);
     *
     * 为什么必须盯这个方法：客户端收到死亡界面包后会自动回一个 PERFORM_RESPAWN，
     * 原版/别的 mod 也会直接调用它。它对"有复活能力"的玩家执行时，会造一个
     * 空背包 + 重生点坐标 + 视角 -180° 的新 ServerPlayer，把玩家状态整个冲掉；
     * 而且旧玩家还挂在 level 里时 addPlayer 会撞 UUID，最终把连接上的玩家变成
     * 未注册实体（后续每个移动包都在 DistanceManager 里 NPE）。
     * 这里只做"通知 + 记录"，还原在下一 tick 完成。
     */
    private static byte[] patchPlayerList(byte[] original, AgentHierarchy hierarchy) {
        ClassReader reader = new ClassReader(original);
        if (isHookPatched(reader, RESPAWN_DESC, "onPlayerListRespawn")) {
            return null;
        }
        ClassWriter writer = newClassWriter(reader, hierarchy);
        final boolean[] patched = {false};
        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (RESPAWN_DESC.equals(descriptor) && isRespawnMethodName(name)) {
                    patched[0] = true;
                    return new RevivalPlayerListRespawnPatcher(mv);
                }
                return mv;
            }
        };
        reader.accept(visitor, ClassReader.SKIP_FRAMES);
        if (!patched[0]) {
            System.out.println(TAG + " 未找到 PlayerList.respawn，跳过: " + RESPAWN_DESC);
            return null;
        }
        return writer.toByteArray();
    }

    /**
     * ServerGamePacketListenerImpl.handleClientCommand(ServerboundClientCommandPacket) 头部注入：
     *   if (RevivalHook.onClientCommand(this, packet)) return;
     * 只用于忽略"玩家活着时客户端仍要求重生"的请求（自动重生风暴的驱动源）。
     */
    private static byte[] patchPacketListener(byte[] original, AgentHierarchy hierarchy) {
        ClassReader reader = new ClassReader(original);
        if (isHookPatched(reader, CLIENT_COMMAND_DESC, "onClientCommand")) {
            return null;
        }
        ClassWriter writer = newClassWriter(reader, hierarchy);
        final boolean[] patched = {false};
        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (CLIENT_COMMAND_DESC.equals(descriptor) && isClientCommandMethodName(name)) {
                    patched[0] = true;
                    return new RevivalClientCommandPatcher(mv);
                }
                return mv;
            }
        };
        reader.accept(visitor, ClassReader.SKIP_FRAMES);
        if (!patched[0]) {
            System.out.println(TAG + " 未找到 handleClientCommand，跳过: " + CLIENT_COMMAND_DESC);
            return null;
        }
        return writer.toByteArray();
    }

    /**
     * 帧计算用的 ClassWriter（用目标类所在 classloader 解析类型），带“不二次定义正在定义中的类”的保护。
     *
     * <p>修复前的问题：{@code getCommonSuperClass} 里直接 {@code Class.forName(type, false, loader)}。
     * 转换 {@code net.minecraft.world.entity.LivingEntity} 时（JVMTI 钩子里正跑本转换器），
     * ASM 为了算栈帧会去加载 {@code Player}/{@code Mob}/{@code Entity} 这些类型，
     * 而 {@code Player} 的父类正是**正在定义中的 LivingEntity** —— 同线程同 loader 二次定义，
     * JVM 抛 {@code LinkageError: attempted duplicate abstract class definition for LivingEntity}，
     * 启动即崩（三份玩家崩溃报告的根因）。</p>
     *
     * <p>现在的策略（三层，越往下越保守，但都保证不二次定义）：</p>
     * <ol>
     *   <li><b>能安全加载就走原路径</b>：两条类型（含父类/父接口闭包）都与正在定义中的类无关时，
     *       仍然用原来的 {@code Class.forName} + {@code isAssignableFrom} 逻辑 —— 行为、结果与修复前
     *       逐条一致，包括 {@code ClassNotFoundException → java/lang/Object}；</li>
     *   <li><b>可能踩到正在定义中的类 → 纯字节码解析</b>（{@link AgentHierarchy#commonSuperClass}）：
     *       不触发任何类加载，结果与 Class 版本等价（类型自身的层次取自它本次转换的字节码，
     *       即 Mixin 处理后的真实字节码）；</li>
     *   <li><b>任何其它 Throwable 兜底</b>：极端情况下 JVM 仍抛 LinkageError 时，退化为字节码解析，
     *       绝不把异常抛回启动线程。</li>
     * </ol>
     */
    private static ClassWriter newClassWriter(ClassReader reader, final AgentHierarchy hierarchy) {
        return new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                if (hierarchy.canLoadSafely(type1) && hierarchy.canLoadSafely(type2)) {
                    try {
                        return hierarchy.loadCommonSuperClass(type1, type2);
                    } catch (ClassNotFoundException e) {
                        // 与修复前完全一致：类型加载不到 → 当作 java/lang/Object
                        return "java/lang/Object";
                    } catch (Throwable ignored) {
                        // 修复前这里会把 LinkageError 直接抛到启动线程 → 崩溃；
                        // 现在退化为下面的纯字节码解析（不加载类，因此不会二次定义）
                    }
                }
                return hierarchy.commonSuperClass(type1, type2);
            }
        };
    }

    /** 目标方法体是否已含 RevivalHook.<hookName> 调用（幂等检测） */
    private static boolean isHookPatched(ClassReader reader, final String desc, final String hookName) {
        final boolean[] found = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                if (!desc.equals(descriptor)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mname,
                                                String mdesc, boolean itf) {
                        if (opcode == Opcodes.INVOKESTATIC && owner.equals(REVIVAL_HOOK)
                                && mname.equals(hookName)) {
                            found[0] = true;
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        return found[0];
    }

    /** official: die ；SRG: m_6667_ ；兼容 func_ 兜底 */
    private static boolean isDieMethodName(String name) {
        return name.equals("die") || name.equals("m_6667_")
                || name.startsWith("m_") || name.startsWith("func_");
    }

    /** official: hurt ；SRG: m_6469_ ；兼容 func_ 兜底 */
    private static boolean isHurtMethodName(String name) {
        return name.equals("hurt") || name.equals("m_6469_")
                || name.startsWith("m_") || name.startsWith("func_");
    }

    /** official: remove ；SRG: m_142687_（描述符已含 RemovalReason，前缀兜底安全） */
    private static boolean isRemoveMethodName(String name) {
        return name.equals("remove") || name.equals("m_142687_")
                || name.startsWith("m_") || name.startsWith("func_");
    }

    /**
     * official: tick ；SRG: m_8119_。
     * 注意：()V 描述符不唯一，这里必须精确匹配方法名，禁止用 m_ 前缀兜底。
     */
    private static boolean isTickMethodName(String name) {
        return name.equals("tick") || name.equals("m_8119_");
    }

    /**
     * official: tickDeath ；SRG: m_6153_。
     * 同上：()V 描述符不唯一，必须精确匹配，否则会误注入大量无参方法。
     */
    private static boolean isTickDeathMethodName(String name) {
        return name.equals("tickDeath") || name.equals("m_6153_");
    }

    /**
     * official: dropAllDeathLoot ；SRG: m_6668_。
     * 描述符与 die 相同（DamageSource）V，必须精确匹配，否则会撞到 die。
     */
    private static boolean isDropLootMethodName(String name) {
        return name.equals("dropAllDeathLoot") || name.equals("m_6668_");
    }

    /**
     * official: respawn ；SRG: m_11236_。
     * 描述符 (ServerPlayer,Z)ServerPlayer 已经足够唯一，这里仍精确匹配方法名，避免误伤。
     */
    private static boolean isRespawnMethodName(String name) {
        return name.equals("respawn") || name.equals("m_11236_");
    }

    /** official: handleClientCommand ；SRG: m_6272_（描述符已含包类型，精确匹配方法名） */
    private static boolean isClientCommandMethodName(String name) {
        return name.equals("handleClientCommand") || name.equals("m_6272_");
    }

    /** ServerGamePacketListenerImpl.handleClientCommand 头部：if (RevivalHook.onClientCommand(this, packet)) return; */
    private static final class RevivalClientCommandPatcher extends MethodVisitor {

        private final Label originalCode = new Label();

        RevivalClientCommandPatcher(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);   // this
            super.visitVarInsn(Opcodes.ALOAD, 1);   // packet
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REVIVAL_HOOK, "onClientCommand",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
            super.visitJumpInsn(Opcodes.IFEQ, originalCode);
            super.visitInsn(Opcodes.RETURN);
            super.visitLabel(originalCode);
        }
    }

    /**
     * PlayerList.respawn 头部：
     *   keepEverything = RevivalHook.onPlayerListRespawn(old, keepEverything);
     * 返回值写回局部变量 2（即原版那个 boolean 参数），实现"强制走保留全部数据的分支"。
     */
    private static final class RevivalPlayerListRespawnPatcher extends MethodVisitor {

        RevivalPlayerListRespawnPatcher(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 1);   // ServerPlayer old
            super.visitVarInsn(Opcodes.ILOAD, 2);   // boolean keepEverything
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REVIVAL_HOOK, "onPlayerListRespawn",
                    "(Ljava/lang/Object;Z)Z", false);
            super.visitVarInsn(Opcodes.ISTORE, 2);  // 写回 keepEverything 参数
        }
    }

    /** ServerPlayer.die 头部：if (RevivalHook.onDeath(this)) return; */
    private static final class RevivalDiePatcher extends MethodVisitor {

        private final Label originalCode = new Label();

        RevivalDiePatcher(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REVIVAL_HOOK, "onDeath",
                    "(Ljava/lang/Object;)Z", false);
            super.visitJumpInsn(Opcodes.IFEQ, originalCode);
            super.visitInsn(Opcodes.RETURN);
            super.visitLabel(originalCode);
        }
    }

    /** LivingEntity.hurt 头部：RevivalHook.onHurt(this, amount); */
    private static final class RevivalHurtPatcher extends MethodVisitor {

        RevivalHurtPatcher(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitVarInsn(Opcodes.FLOAD, 2);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REVIVAL_HOOK, "onHurt",
                    "(Ljava/lang/Object;F)V", false);
        }
    }

    /** ServerPlayer.tick 头部：RevivalHook.onPlayerTick(this);（刷新侧路状态注册表） */
    private static final class RevivalTickPatcher extends MethodVisitor {

        RevivalTickPatcher(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REVIVAL_HOOK, "onPlayerTick",
                    "(Ljava/lang/Object;)V", false);
        }
    }

    /** LivingEntity.tickDeath 头部：if (RevivalHook.onTickDeath(this)) return; */
    private static final class RevivalTickDeathPatcher extends MethodVisitor {

        private final Label originalCode = new Label();

        RevivalTickDeathPatcher(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REVIVAL_HOOK, "onTickDeath",
                    "(Ljava/lang/Object;)Z", false);
            super.visitJumpInsn(Opcodes.IFEQ, originalCode);
            super.visitInsn(Opcodes.RETURN);
            super.visitLabel(originalCode);
        }
    }

    /** Player.remove 头部：if (RevivalHook.onRemove(this, reason)) return; */
    private static final class RevivalRemovePatcher extends MethodVisitor {

        private final Label originalCode = new Label();

        RevivalRemovePatcher(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitVarInsn(Opcodes.ALOAD, 1);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REVIVAL_HOOK, "onRemove",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
            super.visitJumpInsn(Opcodes.IFEQ, originalCode);
            super.visitInsn(Opcodes.RETURN);
            super.visitLabel(originalCode);
        }
    }

    /** LivingEntity.dropAllDeathLoot 头部：if (RevivalHook.onDropLoot(this)) return; */
    private static final class RevivalDropLootPatcher extends MethodVisitor {

        private final Label originalCode = new Label();

        RevivalDropLootPatcher(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REVIVAL_HOOK, "onDropLoot",
                    "(Ljava/lang/Object;)Z", false);
            super.visitJumpInsn(Opcodes.IFEQ, originalCode);
            super.visitInsn(Opcodes.RETURN);
            super.visitLabel(originalCode);
        }
    }
}