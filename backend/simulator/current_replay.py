"""剩余电流原系统的离线对照。地址绑定属于台架约定，不能生成现场配置。"""
from decimal import Decimal, InvalidOperation



def candidates(a, b):
    """对应 saveAlarmData 的取位、类型后缀和关联字段，保留同一回路的不同分支。"""
    for word, raw, entries in (("A", a, A_FIELDS), ("B", b, B_FIELDS)):
        for bit, entry in enumerate(entries):
            if raw & (1 << bit) and entry is not None:
                yield word, bit, *entry


A_FIELDS = (
    *((12 + 3*i, f"ir_loop_{i+1}") for i in range(6)),
    (9, "address_port"), (10, "address_port"),
    *enumerate(("ua", "ub", "uc", "ua", "ub", "uc", "temperature", "humidity"), 1),
)
B_FIELDS = (
    *((13 + 3*i, f"io_loop_{i+1}") for i in range(6)), None, None,
    *((11 + 3*i, f"io_loop_{i+1}") for i in range(6)), None, None,
)


def aggregate_flags(a, b):
    # FireDataServer 的 StationTcpChannel 只合成两项，不把任意置位当作装置故障。
    return (0x40 if (a | b) & 0x003f else 0) | (0x80 if a & 0x0080 else 0)


def wave_values(raw):
    """旧 short 路径舍入前的值与厂家表的无符号换算。回包仍保留原字。"""
    signed = raw if raw < 32768 else raw - 65536
    return signed / 1000, raw / 100


# 按旧写入线程前缀分组，采用 Excel 的十进制地址。跨组写未核实，模拟时整笔拒绝。
GROUPS = ((128, 133), (134, 139), (140, 151), (152, 163), (164, 175), (176, 177))


def setting_word(addr, text):
    """3.js 的 writeSetting 换算。仅接受能精确表达为一个 UINT16 的输入。"""
    if not 128 <= addr <= 177:
        raise ValueError("参数地址超出范围")
    try:
        x = Decimal(text)
        if not x.is_finite() or not -50 <= x <= 65535 or len(x.as_tuple().digits) > 24:
            raise ValueError("数值超出模拟范围")
        if addr in (128, 129, 130, 134, 135, 136, 176, 177):
            x = x * 10 + (500 if addr == 176 else 0)
        if x != int(x) or not 0 <= x <= 65535:
            raise ValueError("换算后须为 0–65535 的整数")
        return int(x)
    except InvalidOperation as exc:
        raise ValueError("请输入十进制数值") from exc
