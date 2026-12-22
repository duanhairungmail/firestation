package cn.firestation.query;

import cn.firestation.acquisition.ParameterPlan;
import cn.firestation.storage.NetworkStore.Equipment;
import cn.firestation.storage.NetworkStore.Inventory;
import cn.firestation.storage.PeripheralReading;
import cn.firestation.storage.PeripheralStore;
import cn.firestation.storage.OperationStore.PartnerAlarm;
import cn.firestation.query.MonitorQueryService.Latest;
import java.util.*;

import static cn.firestation.query.PartnerRequest.time;

/** 按说明书正文保留文本、数字、字段大小写和历史拼写。缺少来源的值保持 null。 */
final class PartnerValues {
    private PartnerValues() {}

    static Map<String,Object> device(Inventory inventory, Equipment d) {
        var row = new LinkedHashMap<String,Object>();
        row.put("id",d.id());
        row.put("deviceName",d.name());
        row.put("comAddress",String.valueOf(d.slave()));
        row.put("deviceSpecType",d.module().equals("current") ? "current" :
                ("smoke_a".equals(d.model()) || "smoke_b".equals(d.model())) ? d.model() : null);
        row.put("deviceAddress",d.siteAddress());
        row.put("deviceFactory",d.manufacturer());
        row.put("deviceSpec",d.model());
        row.put("deviceRemark",d.remarks());
        row.put("deviceOwner",d.owner());
        row.put("deviceOwnerPhone",d.phone());
        row.put("locName",d.location());
        var gateway = inventory.buses().stream().filter(b -> b.id().equals(d.busId())).findFirst().orElseThrow().gatewayId();
        row.put("gateName",inventory.gateways().stream().filter(g -> g.id().equals(gateway)).findFirst().orElseThrow().name());
        row.put("createDate",null);
        row.put("updateDate",null);
        if (d.module().equals("current")) row.put("loopNos",d.loops().stream().map(l -> l.loopNo()).toList());
        return row;
    }

    private static final Map<String,String> GROUPS = Map.of(
            "CLOCK","year1 year2 month day hour minute second",
            "SWITCH","switcha switchb switchc switchd enableday enablenight assit",
            "DAY","fire2flagday fire2delayday fire1flagday fire1delayday checkflagday checkdelayday warningflagday warningdelayday alarmflagday alarmdelayday",
            "NIGHT","fire2flagnight fire2delaynight fire1flagnight fire1delaynight checkflagnight checkdelaynight warningflagnight warningdelaynight alarmflagnight alarmdelaynight",
            "SCHEDULE","assisthourday assistminuteday assisthournight assistminutenight",
            "COMM","address baud", "OPTIONS","airlevel aircheck sound sample scene");

    static Map<String,String> smoke(Latest latest, int[] status, List<ParameterPlan.Snapshot> snapshots) {
        var row = new LinkedHashMap<String,String>();
        for (var group : GROUPS.values()) for (String key : group.split(" ")) row.put(key,null);
        for (String key : ("reset silent suit smokeline errortype alarmtype status indexfire2 indexfire1 indexcheck " +
                "indexwarning indexalarm pipe1 pipe2 pipe3 pipe4 tempsign temperature humidity voltage " +
                "pmodel pname pdyear1 pdyear2 pdmonth").split(" ")) row.put(key,null);
        // 使用同批原字，温度正负位单列，保留正文规定的百分位倍率。
        for (var block : latest.blocks()) for (var v : block.reading().diagnostics())
            row.put(v.metricKey(),String.valueOf(v.rawUint16()));
        if (status != null) {
            row.put("errortype",String.valueOf(status[1]));
            row.put("alarmtype",String.valueOf(status[2]));
            row.put("status",String.valueOf(status[3]));
        }
        for (var snapshot : snapshots) {
            var names = GROUPS.get(snapshot.group()).split(" ");
            if (names.length != snapshot.words().size()) throw new IllegalStateException("读参组与协议不一致");
            for (int i=0;i<names.length;i++) row.put(names[i],snapshot.words().get(i).toString());
        }
        return row;
    }

    static Map<String,Object> alarm(PartnerAlarm item, String name, boolean history) {
        var event = item.event();
        var row = new LinkedHashMap<String,Object>();
        boolean smoke = event.module().equals("smoke");
        row.put("deviceId",event.deviceId());
        row.put("deviceName",name);
        row.put("alarmTime",time(event.firstAt()));
        row.put("alarmType",smoke ? event.type().replace("SMOKE_LEVEL_","modbus_smoke_") : event.type());
        if (!smoke) row.put("loopNo",event.loopNo());
        row.put("alarmContent",event.content() == null ? event.type() : event.content());
        if (history) {
            // 模拟极早期 04 响应的第一个字是烟雾值。剩余电流状态位不代表测量值。
            String frame = item.openingFrame();
            boolean known = smoke && frame!=null && frame.matches("[0-9a-f]{2}0408[0-9a-f]{20}");
            row.put("alarmData",known ? String.valueOf(Integer.parseInt(frame.substring(6,10),16)) : null);
            confirmed(row,event.confirmedAt());
        }
        return row;
    }

    private static void confirmed(Map<String,Object> row, Long at) {
        row.put("alarmConfirm",at == null ? "0" : "1");
        row.put("reset_time",time(at));
    }

    static Map<String,Object> meterAlarm(String kind, PeripheralStore.Alarm event) {
        var row = new LinkedHashMap<String,Object>();
        row.put("deviceType",kind);
        row.put("alarmTime",time(event.startedAt()));
        row.put("alarmContent","低电压告警");
        row.put("alarmData",event.trigger().values().get("voltage").toPlainString());
        confirmed(row,event.confirmedAt());
        return row;
    }

    static Map<String,Object> meter(String kind, PeripheralReading sample, boolean history) {
        var row = new LinkedHashMap<String,Object>();
        var v = sample.values();
        if (history) {
            row.put("id",sample.sampleId());
            row.put("deviceType",kind);
            row.put("dataTime",time(sample.receivedAt()));
        }
        row.put("powerTotal",v.get("energy"));
        row.put("dataVoltage",v.get("voltage"));
        row.put("dataCurrent",v.get("current"));
        row.put("dataPower",v.get("power"));
        if (history || kind.equals("ac")) {
            row.put("powerTotalAsc",v.get("forward"));
            row.put("powerTotalDesc",v.get("reverse"));
            row.put("dataFactor",v.get("factor"));
            row.put("dataFrequency",v.get("frequency"));
        }
        if (history || kind.equals("dc")) {
            row.put("powerSharp",v.get("sharp"));
            row.put("powerPeak",v.get("peak"));
            row.put("powerFlat",v.get("flat"));
            row.put("powerValley",v.get("valley"));
        }
        return row;
    }
}
