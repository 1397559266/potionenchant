package net.diexv.potionenchant.agent;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;

/**
 * AgentCallback — Java Agent 回调入口。
 *
 * 当 JVM 通过 loadAgent0 加载临时 Agent JAR 时，
 * 会调用 agentmain() 将 Instrumentation 实例传递给 AgentLauncher。
 */
public class AgentCallback {

    public static void agentmain(String agentArgs, Instrumentation inst) {
        System.out.println("[PotionEnchantAgentCallback] agentmain invoked, storing Instrumentation");
        for (Class<?> clazz : inst.getAllLoadedClasses()) {
            if (clazz.getName().equals("net.diexv.potionenchant.agent.AgentLauncher")) {
                try {
                    Field f = clazz.getDeclaredField("INST");
                    f.setAccessible(true);
                    f.set(null, inst);
                    System.out.println("[PotionEnchantAgentCallback] Instrumentation stored to AgentLauncher.INST");
                } catch (Throwable e) {
                    System.err.println("[PotionEnchantAgentCallback] Failed to set INST: " + e.getMessage());
                }
            }
        }
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        agentmain(agentArgs, inst);
    }
}
