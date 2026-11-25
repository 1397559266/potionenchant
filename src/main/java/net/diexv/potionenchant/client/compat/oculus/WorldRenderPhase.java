package net.diexv.potionenchant.client.compat.oculus;

/**
 * "是否处于 {@code GameRenderer.renderLevel} 期间"的渲染阶段标记（Oculus 延迟渲染判定用）。
 *
 * <p>为什么需要它 —— 同样是 {@code ItemDisplayContext.GUI} 的物品渲染，其实分两类：
 * <pre>
 *  (a) 世界内、光影合成【之前】的 GUI 上下文绘制：
 *      UniversalHandRenderMixin 用 renderStatic(stack, GUI, …) 画第一人称手里的书/瓶。
 *      它在 {@code GameRenderer.renderLevel} 内部（手部渲染段），画进 Iris 的世界 buffer。
 *      → **必须延迟**到光影合成之后再画，否则会被合成覆盖（不可见）。
 *  (b) HUD/快捷栏，光影合成【之后】的 GUI 绘制：
 *      {@code Gui#renderSlot} → {@code GuiGraphics#renderItem} → {@code ItemRenderer#render(GUI)}。
 *      它在 {@code GameRenderer.renderLevel} 之后执行（render(): renderLevel → bindWrite(main) → gui.render()），
 *      直接画在主渲染目标上。
 *      → **绝不能延迟**：延迟到世界 pass 会被随后绘制的 HUD 盖掉（表现为"快捷栏里没有着色器效果"），
 *        而且入队时捕获的是 HUD 的 pose，下一帧在世界 pass 重放还会画到莫名其妙的位置。
 * </pre>
 *
 * <p>两者的分界线恰好就是 {@code GameRenderer.renderLevel} 的进出（它同时包住了世界渲染与手部渲染段）。
 * 因此由 {@code CosmicAfterLevelMixin} 在 {@code renderLevel} 的 HEAD/TAIL 维护本标记，
 * {@code CosmicBakeModel} 的延迟判定要求它成立。
 *
 * <p>用计数而不是布尔：避免将来出现嵌套调用时被内层提前清掉。
 */
public final class WorldRenderPhase {

    private static int depth = 0;

    public static void enter() {
        depth++;
    }

    public static void exit() {
        if (depth > 0) {
            depth--;
        }
    }

    /** 当前是否处于 {@code GameRenderer.renderLevel} 期间（含手部渲染段） */
    public static boolean isInWorldRender() {
        return depth > 0;
    }

    private WorldRenderPhase() {}
}
