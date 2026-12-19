package cn.firestation.smoke;

import cn.firestation.acquisition.FrameValidator;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.ReadPlan.Block;
import cn.firestation.storage.SampleWriter.Batch;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.util.List;

/** 最新和历史只接受一整个批次。没有“最近一次符号”缓存，也没有从其他批次补字段的入口。 */
public final class SmokeValueResolver {
    private SmokeValueResolver() {}

    public record Point(String metric, Integer raw, BigDecimal value, String unit, String source) {
        // 解析器在构造点之前已核对整批原始质量与版本。离线、过期均不改写采样时的质量。
        @JsonProperty public int scopeNo() { return 0; }
        @JsonProperty public String quality() { return raw == null ? "MISSING" : "VALID"; }
        @JsonProperty public String ruleVersion() { return SmokeReadPlan.VERSION; }
    }

    /**
     * 缺测时仍给出该块应显示的指标与单位。只有 null 表示缺测，0 与 0.00 都是有效读数。
     * 旧页提供的是烟雾单位标注，协议原值没有再乘一万或换算浓度。
     */
    public static List<Point> missing(Block block) {
        return switch (block) {
            case S01 -> smoke(null);
            case S14 -> environment(null, null, null, null);
            default -> throw new IllegalArgumentException("非极早期区块");
        };
    }

    public static List<Point> resolve(ReadPlan plan, Batch batch) {
        var sample = batch.sample();
        // 规则由采集当时的版本决定。增加型号时须保留旧分支，未知版本不能套用当前倍率。
        if (!SmokeReadPlan.VERSION.equals(sample.profile())) {
            throw new IllegalStateException("不支持的极早期历史版本 " + sample.profile());
        }
        // 查询从数据库读取，同一 sampleId 按地址升序装配。重新核对原帧、地址、点名、
        // 质量和版本，防止缺字、跨批符号或被改成工程值的明细悄悄出现在历史中。
        int[] words = FrameValidator.decode(plan, sample.rawFrame());
        var values = batch.values();
        if (!SmokeDecoder.decode(plan, sample, words).equals(values)) {
            throw new IllegalStateException("极早期原帧与同批明细不符 " + sample.sampleId());
        }
        if (plan.block() == Block.S01) return smoke(values.getFirst().rawUint16());
        return environment(values.get(0).rawUint16(), values.get(1).rawUint16(),
                values.get(2).rawUint16(), values.get(3).rawUint16());
    }

    private static List<Point> smoke(Integer raw) {
        return List.of(new Point("smokeline", raw, raw == null ? null : BigDecimal.valueOf(raw),
                "万颗/cc", "地址 1 原值，单位沿用旧页标注"));
    }

    private static List<Point> environment(Integer sign, Integer magnitude, Integer humidity, Integer voltage) {
        // 使用十进制定标构造，保留两位小数。只对非零幅值施加负号，原始字始终保持无符号。
        BigDecimal temperature = hundredths(magnitude);
        if (temperature != null && magnitude != 0 && sign == 1) temperature = temperature.negate();
        return List.of(new Point("temperature", magnitude, temperature, "°C", "同批地址 14 符号、15 幅值"),
                new Point("humidity", humidity, hundredths(humidity), "%", "地址 16"),
                new Point("voltage", voltage, hundredths(voltage), "V", "地址 17"));
    }

    private static BigDecimal hundredths(Integer raw) {
        return raw == null ? null : BigDecimal.valueOf(raw, 2);
    }
}
