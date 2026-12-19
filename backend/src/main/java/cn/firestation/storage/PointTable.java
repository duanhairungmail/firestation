package cn.firestation.storage;

import cn.firestation.acquisition.FrameValidator;
import cn.firestation.acquisition.DecodedFrame;
import cn.firestation.station.ReadPlan;
import cn.firestation.station.ReadPlan.Block;
import cn.firestation.station.StationCatalog;
import cn.firestation.storage.SampleWriter.Value;

import java.util.*;

/**
 * 版本化的原始字契约。启动时逐项比对数据库字典，运行中只用已验证的不可变映射。
 * 新型号应增加版本并保留历史定义，禁止把旧版点名直接换成新版含义。
 */
final class PointTable {
    record Key(String device, String block) {}
    record Point(String profile, String block, int address, String metric, int scope, String rule) {}

    private final Map<Key, ReadPlan> plans = new HashMap<>();
    private final Map<Key, List<Point>> points = new HashMap<>();

    PointTable(StationCatalog catalog) {
        for (var plan : catalog.plans()) {
            var key = new Key(plan.device().id(), plan.block().name());
            plans.put(key, plan);
            points.put(key, definitions(plan));
        }
    }

    private static List<Point> definitions(ReadPlan plan) {
        var list = new ArrayList<Point>();
        String version = plan.device().profile();
        Block block = plan.block();
        switch (block) {
            case S01 -> list.add(new Point(version, "S01", 1, "smokeline", 0, version));
            case S14 -> {
                String[] keys = {"tempsign", "temperature", "humidity", "voltage"};
                for (int i = 0; i < keys.length; i++) list.add(new Point(version, "S14", 14+i, keys[i], 0, version));
            }
            case C00 -> {
                for (int i : List.of(4, 5)) list.add(new Point(version, "C00", i, "statusWord"+i, 0, version));
            }
            case C72 -> {
                // 前三组按指标连续排列，后五项按回路连续排列。未启用的回路仍占原来的位置。
                String[] keys = {"totalLeakage", "resistiveLeakage", "powerFactor", "fundamental", "h3", "h5", "h7", "h9"};
                for (int n = 1; n <= 6; n++) {
                    int base = 93 + 5 * (n - 1);
                    int[] addresses = {74+n, 80+n, 86+n, base, base+1, base+2, base+3, base+4};
                    for (int i = 0; i < keys.length; i++) {
                        list.add(new Point(version, "C72", addresses[i], keys[i], n, version));
                    }
                }
            }
        }
        return List.copyOf(list);
    }

    void verify(List<Point> stored) {
        Set<Point> expected = new HashSet<>();
        points.values().forEach(expected::addAll);
        // 字典还可能包含已停用版本。只对当前计划引用的版本要求完全相等。
        var versions = new HashSet<String>();
        expected.forEach(p -> versions.add(p.profile()));
        var actual = stored.stream().filter(p -> versions.contains(p.profile())).toList();
        if (expected.size() != actual.size() || !expected.containsAll(actual)) {
            throw new IllegalStateException("point_definition 地址、回路、点名或规则版本不匹配");
        }
    }

    List<Point> require(String device, String block) {
        var result = points.get(new Key(device, block));
        if (result == null) throw new IllegalArgumentException("设备或区块未配置");
        return result;
    }

    /** 只接受原计划对应的完整帧。超时由调度器使用单调时钟仲裁，不用墙钟毫秒差推断。 */
    List<Value> decode(Sample s, DecodedFrame response) {
        var definitions = require(s.deviceId(), s.block());
        var plan = plans.get(new Key(s.deviceId(), s.block()));
        var d = plan.device();
        var block = plan.block();
        if (!plan.busId().equals(s.busId()) || !d.profile().equals(s.profile()) || !d.module().equals(s.module())
                || d.slave() != s.slaveAddr() || block.function != s.functionCode() || block.start != s.startAddr()
                || block.count != s.wordCount() || (response != null && response.sample() != s)) {
            throw new IllegalArgumentException("请求快照或原始响应与计划不符");
        }
        // 实时链路复用已认领帧的字数组。独立写库用例只有 Sample，需在这里完成同样的校验。
        int[] words = response == null ? FrameValidator.decode(plan, s.rawFrame()) : response.words();
        var result = new ArrayList<Value>(definitions.size());
        for (Point p : definitions) {
            // 跳过站号、功能码、数据长度，以原始起点定位。C72 的前三个空位不能先删掉。
            int raw = FrameValidator.wordAt(words, block.start, p.address());
            boolean smoke = d.module().equals("smoke");
            if (smoke && raw > switch (p.address()) { case 1 -> 1000; case 14 -> 1; default -> 9999; }) {
                throw new IllegalArgumentException("极早期原值越界 address=" + p.address());
            }
            result.add(new Value(s.sampleId(), p.scope(), p.metric(), p.address(), raw, p.rule(),
                    smoke ? "VALID" : "RAW_ONLY"));
        }
        return List.copyOf(result);
    }
}
