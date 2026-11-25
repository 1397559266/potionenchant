package net.diexv.potionenchant.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 转换期类层次解析器（只读字节码，绝不加载类）。
 *
 * <h2>为什么需要它</h2>
 * {@code ClassWriter(COMPUTE_FRAMES)} 计算栈帧时会回调 {@code getCommonSuperClass}。
 * 修复前那里用 {@code Class.forName(type, false, loader)} 去解析类型，一旦该类型
 * （或其父类/父接口）正是**当前线程正在定义的类**（JVMTI ClassFileLoadHook 里正在跑本转换器），
 * 同一个 loader 就会把同一个类再定义一遍，JVM 直接抛：
 * <pre>
 * java.lang.LinkageError: loader 'TRANSFORMER' @xxx attempted duplicate abstract class definition
 *     for net.minecraft.world.entity.LivingEntity
 * </pre>
 * 启动阶段无捕获 → 进程直接死（三份玩家崩溃报告就是这个）。
 *
 * <h2>它做什么</h2>
 * <ul>
 *   <li>{@link #canLoadSafely(String)}：加载前判断“这次 forName 会不会踩到正在定义中的类”。
 *       只读字节码 + 沿父类/父接口闭包走一遍，不触发任何类加载。</li>
 *   <li>{@link #commonSuperClass(String, String)}：纯字节码版的“公共父类”，
 *       逐条等价于 ASM 默认实现（{@code Class.isAssignableFrom} 那一套）：
 *       类沿 superName 链 + 接口闭包判定祖先，接口节点的 superName（java/lang/Object）不计入，
 *       数组按 JLS 的数组可赋值规则比较组件类型，接口节点的 getSuperclass 视为 null。</li>
 * </ul>
 *
 * <h2>字节码来源</h2>
 * 优先用 {@code inFlight}（本线程正在定义的类 → 该次转换拿到的字节码，即 Mixin/coremod 处理**之后**
 * 的字节码，含 mixin 加的接口，是最准的真相）；其余类型从所在类加载器的资源里读原始 class 文件。
 * 读不到（JDK 类以外的 agent 生成类等）标记为 unresolved，由调用方决定回退策略。
 *
 * <p>本类只在 agent 转换器内部使用，不属于注入字节码引用的 helper（不会影响注入描述符）。</p>
 */
final class AgentHierarchy {

    private static final String OBJECT = "java/lang/Object";
    private static final String CLONEABLE = "java/lang/Cloneable";
    private static final String SERIALIZABLE = "java/io/Serializable";
    private static final String[] NO_INTERFACES = new String[0];

    private final ClassLoader loader;
    private final Map<String, byte[]> inFlight;

    /** 本次转换调用内的类型解析缓存（一次转换一份，无跨线程问题） */
    private final Map<String, Node> nodes = new HashMap<>();

    /** 本次转换调用内的“公共父类”结果缓存（含反向） */
    private final Map<String, String> commonResults = new HashMap<>();

    AgentHierarchy(ClassLoader loader, Map<String, byte[]> inFlight) {
        this.loader = loader != null ? loader : DiexvSwordAgent.class.getClassLoader();
        this.inFlight = inFlight;
    }

    // ==================== 安全判定 ====================

    /**
     * 加载该类型是否安全（不会把正在定义中的类再定义一遍）。
     *
     * <p>判定规则：</p>
     * <ol>
     *   <li>类型名本身就在“正在定义中”的表里 → 不安全（就是它自己）；</li>
     *   <li>数组名 → 不安全（forName 会顺带解析组件类型，可能踩到在定义的类）；</li>
     *   <li>读不到字节码（JDK 类、其它 agent 生成的类、别的加载器私有类）→ 认为安全，
     *       维持修复前的行为（这类类型与在定义中的 Minecraft 类没有父子/接口关系）；</li>
     *   <li>否则沿父类 + 父接口闭包检查是否命中在定义中的类 → 命中即不安全。</li>
     * </ol>
     */
    boolean canLoadSafely(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return false;
        }
        if (inFlight == null || inFlight.isEmpty()) {
            return true;
        }
        if (internalName.charAt(0) == '[') {
            return false;
        }
        if (inFlight.containsKey(internalName)) {
            return false;
        }
        Node node = node(internalName);
        if (!node.resolved) {
            return true;
        }
        return !containsInFlight(internalName);
    }

    // ==================== 原实现（Class 对象版） ====================

    /**
     * 修复前的那套实现，逐行等价保留：只有 {@link #canLoadSafely} 两条类型都通过时才允许走这里，
     * 因此这条路径的行为与本类引入之前完全一致（含 ClassNotFoundException → java/lang/Object）。
     */
    String loadCommonSuperClass(String type1, String type2) throws ClassNotFoundException {
        Class<?> c1 = Class.forName(type1.replace('/', '.'), false, loader);
        Class<?> c2 = Class.forName(type2.replace('/', '.'), false, loader);
        if (c1.isAssignableFrom(c2)) {
            return type1;
        }
        if (c2.isAssignableFrom(c1)) {
            return type2;
        }
        if (c1.isInterface() || c2.isInterface()) {
            return OBJECT;
        }
        do {
            c1 = c1.getSuperclass();
        } while (c1 != null && !c1.isAssignableFrom(c2));
        return c1 != null ? c1.getName().replace('.', '/') : OBJECT;
    }

    // ==================== 纯字节码版（不加载任何类） ====================

    /** 与 ASM 默认 {@code getCommonSuperClass} 等价的公共父类，全程不触发类加载 */
    String commonSuperClass(String type1, String type2) {
        if (type1 == null || type2 == null) {
            return OBJECT;
        }
        // 读不到字节码的类型（JDK 之外、别的加载器私有、agent 生成类等）一律按 Object 处理：
        // 与修复前 Class.forName 抛 ClassNotFoundException 时的结果逐条一致，行为不回退。
        if (!isResolvable(type1) || !isResolvable(type2)) {
            return OBJECT;
        }
        if (type1.equals(type2)) {
            return type1;
        }
        String key = type1 + '\0' + type2;
        String cached = commonResults.get(key);
        if (cached != null) {
            return cached;
        }
        String result = computeCommonSuperClass(type1, type2);
        commonResults.put(key, result);
        commonResults.put(type2 + '\0' + type1, result);
        return result;
    }

    private String computeCommonSuperClass(String type1, String type2) {
        if (isAssignable(type1, type2)) {
            return type1;
        }
        if (isAssignable(type2, type1)) {
            return type2;
        }
        if (isInterface(type1) || isInterface(type2)) {
            return OBJECT;
        }
        // 等价于 Class.getSuperclass() 逐个上溯
        for (String superName = superClassOf(type1); superName != null; superName = superClassOf(superName)) {
            if (isAssignable(superName, type2)) {
                return superName;
            }
        }
        return OBJECT;
    }

    /** {@code b} 能否赋值给 {@code a}（= a 是 b 的父类/父接口/同类）——等价 {@code a.isAssignableFrom(b)} */
    private boolean isAssignable(String a, String b) {
        if (a.equals(b)) {
            return true;
        }
        if (isPrimitive(a) || isPrimitive(b)) {
            return false;
        }
        if (isArray(b)) {
            // 数组只可赋值给 Object / Cloneable / Serializable，或另一个组件类型兼容的数组
            if (OBJECT.equals(a) || CLONEABLE.equals(a) || SERIALIZABLE.equals(a)) {
                return true;
            }
            return isArray(a) && isAssignable(componentOf(a), componentOf(b));
        }
        if (isArray(a)) {
            return false;
        }
        if (OBJECT.equals(a)) {
            // 注意：Object 不是接口的父类型（与 Class.isAssignableFrom 一致）
            return !isInterface(b);
        }
        return hasAncestor(b, a);
    }

    /** 沿 b 的父类链 + 接口闭包查找 target（接口节点不沿 superName 走，因为接口的 superName 是 Object） */
    private boolean hasAncestor(String type, String target) {
        return walkAncestors(type, target, null);
    }

    /** 父类/父接口闭包里是否出现“正在定义中”的类 */
    private boolean containsInFlight(String type) {
        return walkAncestors(type, null, inFlight);
    }

    private boolean walkAncestors(String type, String target, Map<String, byte[]> targets) {
        Set<String> seen = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add(type);
        seen.add(type);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (current.equals(target)) {
                return true;
            }
            if (targets != null && targets.containsKey(current)) {
                return true;
            }
            Node node = node(current);
            if (!node.resolved) {
                continue;
            }
            if (!node.isInterface && node.superName != null && seen.add(node.superName)) {
                queue.add(node.superName);
            }
            for (String parent : node.interfaces) {
                if (seen.add(parent)) {
                    queue.add(parent);
                }
            }
        }
        return false;
    }

    /** 等价 {@code Class.getSuperclass()}：接口/基础类型 → null，数组 → java/lang/Object */
    private String superClassOf(String type) {
        Node node = node(type);
        if (!node.resolved || node.isInterface) {
            return null;
        }
        return node.superName;
    }

    private boolean isInterface(String type) {
        if (isArray(type)) {
            return false;
        }
        Node node = node(type);
        return node.resolved && node.isInterface;
    }

    /** 能否拿到该类型的层次信息（数组可以，解析不到字节码的类不行） */
    private boolean isResolvable(String type) {
        return isArray(type) || node(type).resolved;
    }

    private static boolean isArray(String type) {
        return type != null && !type.isEmpty() && type.charAt(0) == '[';
    }

    /**
     * 数组的组件类型：{@code [Ljava/lang/Object;} → {@code java/lang/Object}；
     * {@code [[I} → {@code [I}；{@code [I} → {@code I}。
     * ASM 传进来的数组名是描述符形式，组件是对象时必须换算成内部名才能继续比较。
     */
    private static String componentOf(String arrayType) {
        String component = arrayType.substring(1);
        if (component.startsWith("L") && component.endsWith(";")) {
            return component.substring(1, component.length() - 1);
        }
        return component;
    }

    private static boolean isPrimitive(String type) {
        if (type == null || type.length() != 1) {
            return false;
        }
        return "VZBCSIJFD".indexOf(type.charAt(0)) >= 0;
    }

    // ==================== 字节码读取与解析 ====================

    private Node node(String name) {
        Node cached = nodes.get(name);
        if (cached != null) {
            return cached;
        }
        Node node = resolve(name);
        nodes.put(name, node);
        return node;
    }

    private Node resolve(String name) {
        if (name == null || name.isEmpty()) {
            return Node.UNRESOLVED;
        }
        if (OBJECT.equals(name)) {
            return Node.OBJECT;
        }
        if (isArray(name)) {
            // 数组：父类是 Object，组件类型由 isAssignable 递归处理
            return Node.array();
        }
        byte[] bytes = bytesOf(name);
        if (bytes == null) {
            return Node.UNRESOLVED;
        }
        try {
            final Node[] holder = new Node[1];
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature,
                                  String superName, String[] interfaces) {
                    holder[0] = new Node(true, (access & Opcodes.ACC_INTERFACE) != 0, superName,
                            interfaces == null ? NO_INTERFACES : interfaces);
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return holder[0] != null ? holder[0] : Node.UNRESOLVED;
        } catch (Throwable t) {
            return Node.UNRESOLVED;
        }
    }

    /** 正在定义中的类 → 本次实际拿到的字节码；否则从类加载器资源里读 */
    private byte[] bytesOf(String internalName) {
        if (inFlight != null) {
            byte[] bytes = inFlight.get(internalName);
            if (bytes != null) {
                return bytes;
            }
        }
        String resource = internalName + ".class";
        byte[] bytes = readResource(loader, resource);
        if (bytes == null) {
            bytes = readResource(ClassLoader.getSystemClassLoader(), resource);
        }
        if (bytes == null) {
            ClassLoader own = AgentHierarchy.class.getClassLoader();
            if (own != null && own != loader) {
                bytes = readResource(own, resource);
            }
        }
        return bytes;
    }

    private static byte[] readResource(ClassLoader loader, String resource) {
        if (loader == null) {
            return null;
        }
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 类型节点 ====================

    private static final class Node {

        static final Node UNRESOLVED = new Node(false, false, null, NO_INTERFACES);
        static final Node OBJECT = new Node(true, false, null, NO_INTERFACES);

        final boolean resolved;
        final boolean isInterface;
        final String superName;
        final String[] interfaces;

        Node(boolean resolved, boolean isInterface, String superName, String[] interfaces) {
            this.resolved = resolved;
            this.isInterface = isInterface;
            this.superName = superName;
            this.interfaces = interfaces;
        }

        static Node array() {
            return new Node(true, false, AgentHierarchy.OBJECT, NO_INTERFACES);
        }
    }
}
