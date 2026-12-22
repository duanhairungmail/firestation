package cn.firestation.storage;

import cn.firestation.acquisition.DecodedFrame;
import java.math.BigDecimal;
import java.util.*;

/** 保存整批换算快照，历史查询不随当前规则重算。双字高位在前只适用于本站模拟器。 */
public record PeripheralReading(String sampleId, long seq, long receivedAt, String model, String version,
                                String frame, int[] words, List<Channel> channels, Map<String,BigDecimal> values,
                                Map<String,Comparison> comparisons, long beforeCount, long lowCount,
                                String interruption, BigDecimal limitV, int threshold, boolean opened) {
    public record Comparison(int address, int legacy, long unsigned, int decimals) {}

    // 模拟规则按有效批次计数。用门槛跨越判断首次触发，正常样本才清零。
    record LowVoltage(long count, boolean opened) {}
    static LowVoltage evaluate(long before, BigDecimal voltage, BigDecimal limit, int threshold) {
        long count = voltage.compareTo(limit)<0 ? before+1 : 0;
        return new LowVoltage(count, before<threshold && count>=threshold);
    }

    public record Channel(int number, Integer coil, Long coilAt, Integer input, Long inputAt,
                          Integer feedback, Long feedbackAt) {}

    // 标准四位响应只证明线圈。独立输入与下游反馈没有采样来源时，数值和时间均为空。
    static List<Channel> channels(int[] words, long at) {
        var result = new ArrayList<Channel>();
        for (int i=0;i<4;i++) {
            Integer coil = i<words.length ? words[i] : null;
            result.add(new Channel(i+1,coil,coil==null?null:at,null,null,null,null));
        }
        return List.copyOf(result);
    }

    static Comparison compare(int[] words, int offset, int decimals) {
        int hi = words[offset], lo = words[offset+1];
        return new Comparison(offset, (short)hi * 256 + (short)lo, ((long)hi << 16) | lo, decimals);
    }

    static PeripheralReading decode(DecodedFrame response, String model, long before, String interruption) {
        var s = response.sample();
        int[] w = response.words();
        var values = new LinkedHashMap<String,BigDecimal>();
        var pairs = new LinkedHashMap<String,Comparison>();
        boolean ac = s.module().equals("ac");
        BigDecimal limit = null;
        int threshold = 0;
        LowVoltage decision = new LowVoltage(0,false);
        if (!s.module().equals("io")) {
            limit = BigDecimal.valueOf(ac ? 198 : 21);
            threshold = ac ? 2 : 4;
            var voltage = BigDecimal.valueOf(w[ac ? 6 : 0],1);
            values.put("voltage", voltage);
            decision = evaluate(before,voltage,limit,threshold);
            pairs.put("current", compare(w, ac ? 7 : 1,3));
            pairs.put("power", compare(w, ac ? 9 : 3,4));
            pairs.put("energy", compare(w, ac ? 0 : 5,2));
            if (ac) {
                pairs.put("forward", compare(w,2,2));
                pairs.put("reverse", compare(w,4,2));
                values.put("factor", BigDecimal.valueOf(w[11],3));
                values.put("frequency", BigDecimal.valueOf(w[12],2));
            } else {
                var names = List.of("sharp","peak","flat","valley");
                for (int i=0; i<4; i++) pairs.put(names.get(i), compare(w,7+i*2,2));
            }
            pairs.forEach((key,p) -> values.put(key,BigDecimal.valueOf(p.unsigned(),p.decimals())));
        }
        return new PeripheralReading(s.sampleId(), s.blockSeq(), s.receivedAt(), model, s.profile(),
                HexFormat.of().formatHex(s.rawFrame()), w,
                s.module().equals("io") ? channels(w,s.receivedAt()) : List.of(),
                values, pairs, before, decision.count(), interruption, limit, threshold, decision.opened());
    }
}
