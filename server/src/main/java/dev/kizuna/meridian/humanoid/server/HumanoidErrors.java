package dev.kizuna.meridian.humanoid.server;

/** 类人实体内容的本地输入错误；跨附属协议错误仍由 Framework 负责定义。 */
final class HumanoidErrors {
    static final String CONFIG = "类人实体配置无效";
    static final String BRAIN = "类人大脑配置无效";
    static final String SPECIES = "类人物种登记无效";
    static final String REGION = "区域真元库存无效";
    static final String CRISIS = "招敌配置无效";
    static final String CRISIS_RECORD = "招敌记录无效";
    static final String ORIGIN = "出身天赋无效";
    static final String OUTFIT = "出生穿戴表无效";
    static final String TEMPLATE = "非人体模板缺少出生生成器";

    private HumanoidErrors() {
        // 错误常量不持有运行状态。
    }

    static IllegalArgumentException invalid(String detail) {
        // 保留业务定位信息，调用方可以在配置或生成入口直接修正输入。
        return new IllegalArgumentException(detail);
    }
}
