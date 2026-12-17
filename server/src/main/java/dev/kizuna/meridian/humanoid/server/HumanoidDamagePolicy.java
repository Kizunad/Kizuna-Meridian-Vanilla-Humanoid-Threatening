package dev.kizuna.meridian.humanoid.server;

import dev.kizuna.meridian.human.server.HumanDamage;
import dev.kizuna.meridian.protocol.HealthProtobuf;
import dev.kizuna.meridian.protocol.pb.BodyMessages.BodySnapshot;
import dev.kizuna.meridian.protocol.pb.HealthMessages.DamageContext;
import dev.kizuna.meridian.protocol.pb.HealthMessages.DamageResolution;
import dev.kizuna.meridian.server.BodyDamageHandler;

import java.util.Objects;
import java.util.function.BiFunction;

/** 按物种死亡规则选择伤害裁定：损伤分配都走 Human 人体规则，永不死亡的物种只去掉致死结论。 */
public final class HumanoidDamagePolicy {
    private HumanoidDamagePolicy() {
        // 纯工厂，不持有身体。
    }

    public static BodyDamageHandler forSpecies(HumanoidSpecies species) {
        // 内置物种没有登记定义，按人体规则判死。
        Objects.requireNonNull(species, "species");
        var human = new HumanDamage(species.entityId());
        var verdict = species.bodyRules().death();
        if (verdict != null) {
            return new Decided(human, (context, result) -> {
                var wounded = wounded(context.getBody(), result);
                return result.toBuilder().setLethal(verdict.lethal(wounded, result)).build();
            });
        }
        HumanoidDeathRule rule = species.definition()
                .map(HumanoidSpeciesDefinition::deathRule)
                .orElse(HumanoidDeathRule.HUMAN);
        if (rule == HumanoidDeathRule.NEVER) {
            return new Decided(human, (context, result) -> survive(result));
        }
        return human;
    }

    /**
     * 先按人体规则分配损伤，再由物种改判致死。字节入口解码一次上下文、编码一次结果；
     * 对象入口直接拿核心给的上下文，不编不解（结果由核心校验）。两条入口算的是同一个函数。
     */
    private record Decided(HumanDamage human,
                           BiFunction<DamageContext, DamageResolution, DamageResolution> decide)
            implements BodyDamageHandler {
        @Override
        public byte[] resolve(byte[] payload) {
            return HealthProtobuf.encodeResolution(resolve(HealthProtobuf.decodeContext(payload)));
        }

        @Override
        public DamageResolution resolve(DamageContext context) {
            return decide.apply(context, human.resolve(context));
        }
    }

    private static BodySnapshot wounded(BodySnapshot prior, DamageResolution resolution) {
        // 裁决读取本击所有损失扣除后的局部 HP；权威提交、保命和死亡释放仍由框架处理。
        var body = prior.toBuilder();
        for (var loss : resolution.getLossesList()) {
            var target = loss.getTarget();
            double amount = loss.getHp();
            switch (target.getModuleCase()) {
                case PART_ID -> body.getPartStatesBuilderList().stream()
                        .filter(part -> part.getId().equals(target.getPartId())).findFirst()
                        .ifPresent(part -> part.setHp(Math.max(0, part.getHp() - amount)));
                case TISSUE_ID -> body.getTissueStatesBuilderList().stream()
                        .filter(tissue -> tissue.getId().equals(target.getTissueId())).findFirst()
                        .ifPresent(tissue -> tissue.setHp(Math.max(0, tissue.getHp() - amount)));
                case ORGAN_ID -> body.getOrganStatesBuilderList().stream()
                        .filter(organ -> organ.getId().equals(target.getOrganId())).findFirst()
                        .ifPresent(organ -> organ.setHp(Math.max(0, organ.getHp() - amount)));
                default -> throw HumanoidErrors.invalid("伤害目标缺少部位、组织或器官");
            }
        }
        return body.build();
    }

    static byte[] survive(byte[] resolution) {
        return HealthProtobuf.encodeResolution(survive(HealthProtobuf.decodeResolution(resolution)));
    }

    static DamageResolution survive(DamageResolution decided) {
        // 剂量、蔓延与各目标损失原样保留，只把致死改为否。
        return decided.toBuilder()
                .setLethal(false /* lethal */)
                .build();
    }
}
