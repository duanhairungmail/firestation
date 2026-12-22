package cn.firestation.acquisition;

import cn.firestation.station.StationConfig.Device;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.*;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

/** 仅供模拟操作通道。设备类型、读区间、写功能码及各字段的编码全部由站端选择。 */
public record ParameterPlan(String group, int function, int start, int count, int writeFunction,
                            List<Field> fields) {
    public record Field(int address, String name, int min, int max, int scale, int offset, String unit,
                        List<String> choices) {
        // min、max 限制原字。旧页换算只用于台架，不能推断厂家允许的现场量程。
        int encode(Object input) {
            if (!(input instanceof String text) || !text.matches("-?[0-9]{1,5}(\\.[0-9])?"))
                throw invalid(name + " 请输入十进制数值");
            try {
                int value = new BigDecimal(text).multiply(BigDecimal.valueOf(scale)).intValueExact() + offset;
                if (value >= min && value <= max) return value;
            } catch (ArithmeticException ignored) {
                // 换算后不能保留小数，禁止静默舍入。
            }
            throw invalid(name + " 超出范围或精度不符");
        }
    }

    public record Snapshot(String deviceId, String group, long revision, long readAt, int writeFunction,
                           List<Field> fields, List<Integer> words) {}

    private static ResponseStatusException invalid(String reason) {
        return new ResponseStatusException(BAD_REQUEST, reason);
    }

    private static Field field(int address, String name, int low, int high, String... choices) {
        return new Field(address, name, low, high, 1, 0, "原字", List.of(choices));
    }

    private static ParameterPlan words(String group, int fc, List<Field> fields) {
        int first = fields.getFirst().address();
        return new ParameterPlan(group, 3, first, fields.getLast().address() - first + 1, fc, List.copyOf(fields));
    }

    public static ParameterPlan of(Device device, String group) {
        if ("current".equals(device.module())) return current(group);
        return switch (group) {
            case "DAY", "NIGHT" -> {
                int start = group.equals("DAY") ? 8 : 18;
                var fields = new ArrayList<Field>();
                for (String level : List.of("火警 2", "火警 1", "巡警", "预警", "示警")) {
                    String prefix = level.startsWith("火警") ? level + " " : level;
                    fields.add(field(start++, prefix + "阈值", 1, 255));
                    fields.add(field(start++, prefix + "延时", 0, 60));
                }
                yield words(group, 16, fields);
            }
            case "CLOCK" -> words(group, 16, List.of(field(1,"世纪",20,20), field(2,"年（后两位）",0,99),
                    field(3,"月",1,12), field(4,"日",1,31), field(5,"时",0,23), field(6,"分",0,59), field(7,"秒",0,59)));
            case "SCHEDULE" -> words(group, 16, List.of(field(28,"白天起始小时",0,23), field(29,"白天起始分钟",0,59),
                    field(30,"夜间起始小时",0,23), field(31,"夜间起始分钟",0,59)));
            case "SWITCH" -> {
                var fields = new ArrayList<Field>();
                int[] addresses = {1,2,3,4,5,6,9};
                for (int address : addresses) {
                    String name = switch (address) {
                        case 5 -> "白天使能";
                        case 6 -> "夜间使能";
                        case 9 -> "场景辅助";
                        default -> "管道 " + address;
                    };
                    fields.add(field(address,name,0,1,"关闭","开启"));
                }
                // 7 复位、8 静音只能通过控制入口，绝不将它们拼入参数写入。
                yield new ParameterPlan(group,1,1,9,5,List.copyOf(fields));
            }
            case "OPTIONS" -> words(group,6,List.of(field(34,"气流级别",1,3,"极灵敏","灵敏","普通"),
                    field(35,"气流检测",0,1,"关闭","开启"), field(36,"设备声音",0,1,"关闭","开启"),
                    field(37,"采样能力",20,100), field(39,"应用场景",1,4,"洁净环境","普通环境","复杂环境","严苛环境")));
            case "COMM" -> words(group,0,List.of(field(32,"通信地址",1,255),field(33,"波特率编码",0,10)));
            default -> throw invalid("极早期设备不支持该参数组");
        };
    }

    private static ParameterPlan current(String group) {
        if (group.equals("MODEL")) return words(group,0,List.of(field(0,"型号",0,65535),
                field(1,"硬件版本",0,65535),field(2,"软件版本",0,65535),field(3,"协议版本",0,65535)));
        if (group.equals("ENV")) return words(group,16,List.of(
                new Field(176,"温度上限",0,65535,10,500,"°C",List.of()),
                new Field(177,"湿度上限",0,1000,10,0,"%",List.of())));
        int start = switch (group) {
            case "UNDER" -> 128;
            case "OVER" -> 134;
            case "I0" -> 140;
            case "IR" -> 152;
            case "OPEN" -> 164;
            default -> throw invalid("剩余电流设备不支持该参数组");
        };
        boolean voltage = start < 140;
        int n = voltage ? 3 : 6;
        var fields = new ArrayList<Field>();
        // 先连续存放全部阈值，再存放各自延时，不能按阈值、延时交错编码。
        for (int i = 0; i < n * 2; i++) {
            String prefix = voltage ? "ABC".charAt(i % n) + " 相" : (i % n + 1) + " 路";
            fields.add(voltage && i < n ? new Field(start+i,prefix+"阈值",0,65535,10,0,"V",List.of())
                    : field(start+i, prefix + (i < n ? "阈值" : "延时"),0,65535));
        }
        return words(group,16,fields);
    }

    public Snapshot read(SimulationChannel channel, SimulationChannel.Target target, long revision) {
        var reply = channel.exchange(target, SimulationChannel.frame(target.device().slave(),function,start,count));
        if (!reply.outcome().equals("VALID")) throw new ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "参数读取失败 · " + reply.outcome());
        int[] data = function == 1 ? null : FrameValidator.words(reply.frame(),count);
        var values = fields.stream().map(f -> {
            int i = f.address() - start;
            return data == null ? (reply.frame()[3 + i / 8] >> (i % 8)) & 1 : data[i];
        }).toList();
        return new Snapshot(target.device().id(),group,revision,System.currentTimeMillis(),writeFunction,fields,values);
    }

    public record Write(byte[] frame, List<Integer> words) {}

    public Write prepare(Device device, List<?> expected, List<?> inputs) {
        if (writeFunction == 0 || expected.size()!=fields.size() || inputs.size()!=fields.size())
            throw invalid("参数组只读或字段数量不符");
        var values = new ArrayList<Integer>();
        int changed = -1;
        for (int i=0;i<fields.size();i++) {
            if (!(expected.get(i) instanceof Integer old) || old<0 || old>65535) throw invalid("原值无效");
            int next = fields.get(i).encode(inputs.get(i));
            values.add(next);
            if (old != next) {
                if (changed>=0 && writeFunction!=16) throw invalid("单写参数每次只能设置一项");
                changed = i;
            }
        }
        if (changed<0) throw invalid("没有参数变化");
        if (group.equals("CLOCK")) {
            try {
                LocalDateTime.of(2000+values.get(1),values.get(2),values.get(3),values.get(4),values.get(5),values.get(6));
            } catch (DateTimeException badDate) {
                throw invalid("设备日期无效");
            }
        }
        if (writeFunction==16) return new Write(SimulationChannel.writeGroup(device.slave(),start,values),values);
        int value = values.get(changed);
        if (writeFunction==5) value *= 0xff00;
        return new Write(SimulationChannel.frame(device.slave(),writeFunction,fields.get(changed).address(),value),values);
    }
}
