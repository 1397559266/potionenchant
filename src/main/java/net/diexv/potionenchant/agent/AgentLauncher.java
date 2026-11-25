package net.diexv.potionenchant.agent;

import java.io.*;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.jar.Attributes.Name;

/**
 * AgentLauncher — 动态 Agent 加载器。
 *
 * 通过反射调用 sun.instrument.InstrumentationImpl.loadAgent0()
 * 实现运行时动态加载 Java Agent（类似 attach API，但无需 external process）。
 *
 * 使用方式：
 *   AgentLauncher.start();
 *
 * 调用链路：
 *   1. 创建临时 JAR（Manifest 指定 AgentCallback 为 Agent-Class）
 *   2. 通过 DiexvBase 将 AgentCallback 定义到 SystemClassLoader
 *   3. 反射调用 loadAgent0(tempJarPath)
 *   4. JVM 加载临时 JAR → 调用 AgentCallback.agentmain()
 *   5. AgentCallback 将 Instrumentation 存入 AgentLauncher.INST
 *   6. 将当前 Agent JAR 附加到 SystemClassLoader 搜索路径
 */
public class AgentLauncher {

    /** 由 AgentCallback 设置的 Instrumentation 实例 */
    public static volatile Instrumentation INST;

    private static final PrintWriter LOG;
    static {
        PrintWriter pw = null;
        try {
            String gameDir = System.getProperty("gameDir");
            if (gameDir == null) gameDir = ".";
            File logDir = new File(gameDir, "logs");
            logDir.mkdirs();
            pw = new PrintWriter(
                    new FileWriter(new File(logDir, "AgentLauncher.log"), true), true);
        } catch (Exception e) {
            pw = new PrintWriter(System.out, true);
        }
        LOG = pw;
    }

    private static void log(String msg) {
        LOG.println("[PotionEnchantAgentLauncher] " + msg);
        LOG.flush();
    }

    /**
     * 启动动态 Agent 加载。
     *
     * 通过 loadAgent0 在运行时动态加载 Agent，
     * 获取 Instrumentation 实例，可用于后续注册 ClassFileTransformer。
     */
    public static void start() {
        log("start() invoked");
        try {
            // 1. 创建临时 JAR，Manifest 指定 AgentCallback 为 Agent-Class
            Manifest manifest = new Manifest();
            Attributes attrs = manifest.getMainAttributes();
            attrs.put(Name.MANIFEST_VERSION, "1.0");
            attrs.put(new Name("Launcher-Agent-Class"), AgentCallback.class.getName());
            attrs.put(new Name("Can-Redefine-Classes"), "true");
            attrs.put(new Name("Can-Retransform-Classes"), "true");
            Path jar = Files.createTempFile("potionenchant_agent_", ".jar");
            jar.toFile().deleteOnExit();

            try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jar.toFile()), manifest)) {
                jos.flush();
            }

            log("Temp agent JAR created: " + jar);

            // 2. 将 AgentCallback 定义到 SystemClassLoader
            DiexvBase.defineClassInPackage(ClassLoader.getSystemClassLoader(),
                    AgentLauncher.class, AgentCallback.class.getName());
            log("AgentCallback defined in SystemClassLoader");

            // 3. 反射调用 loadAgent0 — 触发 JVM 加载 Agent
            DiexvBase.invoke(Class.forName("sun.instrument.InstrumentationImpl"),
                    "loadAgent0", jar.toString());
            log("loadAgent0 invoked");

            // 4. 等待 Instrumentation 就绪
            long timeout = System.currentTimeMillis() + 5000L;
            while (INST == null && System.currentTimeMillis() < timeout) {
                Thread.sleep(10L);
            }
            if (INST == null) {
                log("WARN: Agent load timeout (5s), Instrumentation not received");
                throw new RuntimeException("Agent load timeout");
            }
            log("Instrumentation received: " + INST);

            // 5. 把注入代码引用的辅助类 define 到 SystemClassLoader（纯 Java defineClass，兼容移动 JVM；
            //    不采用 appendToSystemClassLoaderSearch——其原生调用 appendToClassLoaderSearch0
            //    在部分 JVM（如 FCL 手机启动器的 aarch64 HotSpot）会导致 JVM 原生崩溃）
            try {
                DiexvBase.defineClassInPackage(ClassLoader.getSystemClassLoader(),
                        AgentLauncher.class, "net.diexv.potionenchant.agent.DiexvSwordZeroState");
                log("DiexvSwordZeroState defined in SystemClassLoader");
            } catch (Throwable e) {
                log("WARN: Failed to define helper class: " + e);
            }

            // 复活注入（真死亡 + 真重生）的挂载点：ServerPlayer.die / LivingEntity.hurt 注入调用的 helper
            try {
                DiexvBase.defineClassInPackage(ClassLoader.getSystemClassLoader(),
                        AgentLauncher.class, "net.diexv.potionenchant.agent.RevivalHook");
                log("RevivalHook defined in SystemClassLoader");
            } catch (Throwable e) {
                log("WARN: Failed to define RevivalHook: " + e);
            }

            log("AgentLauncher startup complete. INST is ready for transformer registration.");

        } catch (Throwable e) {
            log("FATAL: start failed: " + e);
            e.printStackTrace(LOG);
        }
    }

    /**
     * 便捷方法：注册 ClassFileTransformer 到已获取的 Instrumentation。
     */
    public static void addTransformer(ClassFileTransformer transformer, boolean canRetransform) {
        if (INST == null) {
            log("ERROR: Cannot add transformer — INST is null. Call start() first.");
            return;
        }
        INST.addTransformer(transformer, canRetransform);
        log("Transformer registered: " + transformer.getClass().getName());
    }
}