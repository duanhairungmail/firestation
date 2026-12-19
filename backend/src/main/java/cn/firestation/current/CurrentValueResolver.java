package cn.firestation.current;

import cn.firestation.acquisition.FrameValidator;
import cn.firestation.station.ReadPlan;
import cn.firestation.storage.SampleWriter.Batch;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** 仅供核对显示。每次从同批 UINT16 重算，两个来源均无权回写原值或生成告警。 */
public final class CurrentValueResolver {
    private CurrentValueResolver() {}

    // enabled 表示当前台账的启用标记。设备级状态没有回路、旧链路倍率或协议单位。
    public record Point(int scopeNo, Boolean enabled, String metric, int address, Integer raw,
                        Integer legacyShort, BigDecimal legacyValue, String legacyUnit,
                        BigDecimal protocolValue, String source, String hex) {
        // RAW_ONLY 只确认寄存器原值。旧页和协议倍率不一致时，禁止任选一列冒充正式工程值。
        @JsonProperty public BigDecimal value() { return null; }
        @JsonProperty public String unit() { return null; }
        @JsonProperty public String quality() { return raw == null ? "MISSING" : "RAW_ONLY"; }
        @JsonProperty public String ruleVersion() { return CurrentReadPlan.VERSION; }
        @JsonProperty public BigDecimal comparisonValue() { return protocolValue; }
        @JsonProperty public String comparisonUnit() { return null; }
        @JsonProperty public String protocolUnit() { return null; }
    }

    public static List<Point> resolve(ReadPlan plan, Batch batch, Map<Integer, Boolean> settings) {
        var registers = CurrentDecoder.registers(plan.block());
        if (batch == null) {
            // 冷启动仍保持固定的 48+2 行定义，零是有效数值，缺测只能用 null。
            return registers.stream().map(p -> display(p, null, settings.get(p.scope()))).toList();
        }
        var sample = batch.sample();
        int[] words = FrameValidator.decode(plan, sample.rawFrame());
        var decoded = CurrentDecoder.decode(plan, sample, words);
        // 同时核对批次、设备、版本、地址、质量和每个原始字，任何差异拒绝整批展示。
        if (!decoded.equals(batch.values())) {
            throw new IllegalStateException("剩余电流原帧与明细不符 " + sample.sampleId());
        }
        return registers.stream().map(p -> display(p, words[p.address() - plan.block().start],
                settings.get(p.scope()))).toList();
    }

    static Point display(CurrentDecoder.Register p, Integer raw, Boolean enabled) {
        if (p.scope() == 0) {
            return new Point(0, null, p.metric(), p.address(), raw, null, null, null, null,
                    "设备状态原字，位语义待核", raw == null ? null : "0x%04X".formatted(raw));
        }
        if (enabled == null) throw new IllegalStateException("缺少回路配置 " + p.scope());
        // 旧系统先将字解释为有符号 short，再套旧页系数。协议列始终直接使用无符号字。
        // 以十进制 unscaledValue 和 scale 构造，禁止先做整数除法或经由浮点数取整。
        Integer signed = raw == null ? null : (int) (short) raw.intValue();
        boolean leakage = p.metric().equals("totalLeakage") || p.metric().equals("resistiveLeakage");
        boolean factor = p.metric().equals("powerFactor");
        boolean wave = !leakage && !factor;
        BigDecimal legacy = signed == null ? null : BigDecimal.valueOf(signed, leakage ? 0 : 3);
        BigDecimal protocol = wave && raw != null ? BigDecimal.valueOf(raw, 2) : null;
        String source = leakage ? "旧页原值标 mA，协议倍率及单位待核"
                : factor ? "旧页除以 1000，协议待核" : "旧页 ×0.001 mA，协议 ×0.01，协议单位待核";
        return new Point(p.scope(), enabled, p.metric(), p.address(), raw, signed, legacy,
                factor ? null : "mA", protocol, source, null);
    }
}
