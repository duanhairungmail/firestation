"""中文设备模拟面板。默认完全离线，指定 --port 才连接独立回环测试 Broker。"""
import argparse
from contextlib import nullcontext
from datetime import datetime
from functools import partial
from pathlib import Path
import tkinter as tk
from tkinter import ttk
from tkinter.scrolledtext import ScrolledText

from current_replay import candidates, setting_word, wave_values
from devices import DEVICES, LEVELS, LINES, MODES, PROFILES, DeviceRunner, Smoke, request

FAULTS = ["气流堵塞", "气流漏气", "风扇故障", "显示屏通信"] + [
    f"系统故障{i}" for i in range(1, 11)] + ["温湿度传感器", "电压故障"]
TARGET = Path(__file__).resolve().parents[1] / "target"


def row(parent):
    box = ttk.Frame(parent)
    box.pack(fill="x", pady=3)
    return box


def button(box, label, command):
    btn = ttk.Button(box, text=label, command=command, width=0)
    btn.pack(side="left", padx=3, ipadx=5, ipady=2)
    return btn


class Panel:
    def __init__(self, root, runner, gateway=None):
        self.root, self.runner, self.gateway = root, runner, gateway
        root.title("消防监测站   /   设备模拟器")
        root.option_add("*Font", ("Microsoft YaHei UI", 10))
        root.configure(bg="#102d49")
        ttk.Style().configure(".", font=("Microsoft YaHei UI", 10))
        title = "本机 MQTT 模拟网关" if gateway else "离线模拟 · 不连接现场"
        tk.Label(root, text="设备模拟器     /     " + title, font=("Microsoft YaHei UI", 13, "bold"),
                 bg="#102d49", fg="white", anchor="w", padx=18, pady=10).pack(fill="x")
        body = ttk.Frame(root, padding=(14, 8))
        body.pack(fill="both", expand=True)
        top = row(body)
        self.device = tk.StringVar(value="S-A")
        for key, (bus, slave) in DEVICES.items():
            dev = runner.devices[key]
            kind = dev.profile if isinstance(dev, Smoke) else "六回路剩余电流"
            ttk.Radiobutton(top, text=f"{key}  {kind}  /  {bus}-{slave}", value=key,
                            variable=self.device, command=self.select).pack(side="left", padx=8)
        if gateway:
            button(top, "电表与干接点", self.show_peripherals)
        self.summary = tk.Label(body, anchor="w", padx=10, pady=7, font=("Microsoft YaHei UI", 11, "bold"))
        self.summary.pack(fill="x", pady=5)
        self.events = ttk.LabelFrame(body, text=" 现场条件 · 可同时触发多项 ", padding=6)
        self.events.pack(fill="x")
        tools = row(body)
        self.connection = button(tools, "模拟断线", self.toggle)
        button(tools, "恢复现场条件", self.recover)
        button(tools, "读取状态", self.read)
        self.actions = ttk.LabelFrame(body, text=" 控制模拟 · 仅操作内存设备 ", padding=6)
        self.actions.pack(fill="x", pady=3)
        ttk.Label(body, text="报文记录    TX 请求    RX 响应    复位与清警不会解除仍存在的现场异常").pack(anchor="w")
        self.log = ScrolledText(body, height=8, width=90, bg="#102337", fg="#d7e8f8",
                                font=("Consolas", 10), state="disabled", padx=8, pady=5)
        self.log.pack(fill="both", expand=True, pady=5)
        self.select()
        self.write("选择设备后点击告警或故障。再点一次已选故障或回路即可单独恢复。")
        self.tick()

    def show_peripherals(self):
        window = tk.Toplevel(self.root)
        window.title("外设样本 · 仅供读取")
        rack = self.runner.peripherals
        for key, name in (("ac", "交流表"), ("dc", "直流表"), ("io", "干接点")):
            line = row(window)
            ttk.Label(line, text=name, width=8).pack(side="left")
            choices = [("normal", "在线"), ("offline", "断线")]
            if key != "io":
                choices.append(("low", "低压"))
            for mode, label in choices:
                button(line, label, partial(rack.states.__setitem__, key, mode))
        line = row(window)
        ttk.Label(line, text="线圈回放").pack(side="left")
        for n in range(5):
            button(line, f"仅 {n} 开" if n else "全关", partial(setattr, rack, "mask", 1 << (n-1) if n else 0))
        state = ttk.Label(window, padding=10)
        state.pack()
        def update():
            state.configure(text=f"交流 {rack.states['ac']}　直流 {rack.states['dc']}　IO {rack.states['io']}　4→1 {rack.mask:04b}")
            window.after(300, update)
        update()

    @property
    def dev(self):
        return self.runner.devices[self.device.get()]

    def write(self, text):
        self.log.configure(state="normal")
        self.log.insert("end", datetime.now().strftime("%H:%M:%S.%f")[:-3] + "  " + text + "\n")
        if int(self.log.index("end-1c").split(".")[0]) > 500:
            self.log.delete("1.0", "51.0")
        self.log.see("end")
        self.log.configure(state="disabled")

    def select(self):
        for area in (self.events, self.actions):
            for widget in area.winfo_children():
                widget.destroy()
        dev = self.dev
        self.checks = []
        if not isinstance(dev, Smoke):
            box = row(self.events)
            self.replay = tk.BooleanVar(value=dev.replay)
            ttk.Checkbutton(box, text="旧系统回放", variable=self.replay,
                            command=self.switch_current).pack(side="left")
            ttk.Label(box, text="两种模式分别保留输入。A → 字4、B → 字5 为台架假设。").pack(side="left")
        box = row(self.events)
        if isinstance(dev, Smoke):
            self.level = tk.IntVar(value=dev.level)
            for i, label in enumerate(LEVELS):
                ttk.Radiobutton(box, text=label, variable=self.level, value=i,
                                command=partial(self.change, level=i)).pack(side="left", padx=6)
            names = FAULTS.copy()
            if dev.profile != "V1.5":
                names[11] = "云室通信"
            for index, name in enumerate(names):
                if index % 4 == 0:
                    box = row(self.events)
                self.check(box, "faults", index, name, 17)
        elif dev.replay:
            # 标签表示旧系统的关联字段，同一测点的两组位不能合并。
            for key, prefix, labels in (
                ("alarm_a", "A", [f"阻{i+1}" for i in range(6)] + ["端口", "故障", "Ua", "Ub", "Uc",
                                                                    "Ua", "Ub", "Uc", "温度", "湿度"]),
                ("alarm_b", "B", ([f"总{i+1}" for i in range(6)] + ["未知", "未知"]) * 2),
            ):
                for i, label in enumerate(labels):
                    if i == 8 or (i == 0 and prefix == "B"):
                        box = row(self.events)
                    self.check(box, key, i, f"{prefix}{i} {label}", 10)
            ttk.Label(self.events, text="阻 / 总表示旧关联测点。A7 与低六位分别参与故障和越限汇总。").pack(anchor="w")
        else:
            for i in range(6):
                self.check(box, "loops", i, f"{i+1}路越限", 10)
            for i in range(16):
                if i % 8 == 0:
                    box = row(self.events)
                self.check(box, "faults", i, f"位 {i}", 7)
            ttk.Label(self.events, text="模拟约定：字4为故障位，字5低六位为越限。辅控汇总另行显示。").pack(anchor="w")
        box = row(self.actions)
        if isinstance(dev, Smoke) and dev.profile == "申弘":
            ttk.Label(box, text="申弘协议仅模拟读取，未提供写指令。").pack(side="left")
        else:
            self.mode = ttk.Combobox(box, values=list(MODES.values()), state="readonly", width=17)
            self.mode.current(0)
            self.mode.pack(side="left", padx=4)
            if isinstance(dev, Smoke):
                button(box, "复位", partial(self.control, 5, 7, 0xff00))
                if dev.profile == "V1.5":
                    for label, fc, addr, value in [("静音", 5, 8, 0), ("取消静音", 5, 8, 0xff00),
                                                   ("火警测试", 6, 38, 1), ("故障测试", 6, 38, 6),
                                                   ("结束测试", 6, 38, 0)]:
                        button(box, label, partial(self.control, fc, addr, value))
            else:
                button(box, "模拟清警", partial(self.control, 16, 11, 1))
                if dev.replay:
                    button(box, "参数读写与谐波对照", self.current_values)
                    ttk.Label(box, text="清警值 1 仅供模拟").pack(side="left", padx=4)
            if self.gateway:
                box = row(self.actions)
                button(box, "用于下次 MQTT 控制", self.arm)
                self.waiting = ttk.Label(box)
                self.waiting.pack(side="left", padx=6)
        self.refresh()

    def switch_current(self):
        self.dev.replay = self.replay.get()
        self.select()
        self.write("C-A 切换到" + ("旧系统回放" if self.dev.replay else "简易模式"))
        self.read()

    def current_values(self):
        """在子窗口操作内存设备。参数经控制回执队列，谐波只改变测量输入。"""
        win = tk.Toplevel(self.root)
        win.title("C-A  ·  参数读写与谐波对照")
        win.transient(self.root)
        win.grab_set()
        body = ttk.Frame(win, padding=14)
        body.pack(fill="both", expand=True)
        ttk.Label(body, text="参数 128–177    电压阈值、温湿度输入旧页面值，其余输入原字").pack(anchor="w")
        line = row(body)
        addr = ttk.Combobox(line, values=list(range(128, 178)), state="readonly", width=6)
        addr.current(0)
        addr.pack(side="left")
        value = ttk.Entry(line, width=12)
        value.insert(0, "220.5")
        value.pack(side="left", padx=5)
        result = tk.StringVar()
        wave_result = tk.StringVar()

        def parameter(write):
            a = int(addr.get())
            if not self.dev.online:
                result.set("设备离线，未操作")
                return
            try:
                if write:
                    self.control(16, a, setting_word(a, value.get().strip()))
                reply = self.send(3, a, 1)
                if reply is None or reply[:3] != bytes((2, 3, 2)):
                    result.set("无有效读回，请查看主窗口报文")
                else:
                    word = int.from_bytes(reply[3:5], "big")
                    result.set(f"地址 {a}    独立读回原字 {word}    回执见主窗口")
            except ValueError as exc:
                result.set(str(exc))

        button(line, "写入并读回", partial(parameter, True))
        button(line, "只读", partial(parameter, False))
        ttk.Label(body, textvariable=result).pack(anchor="w", pady=4)
        ttk.Separator(body).pack(fill="x", pady=8)
        ttk.Label(body, text="每路依次为基波、3、5、7、9 次。只注入原字，不发送控制。").pack(anchor="w")
        line = row(body)
        wave = ttk.Combobox(line, values=[f"{i}  第{(i-93)//5+1}路 {('基波','3次','5次','7次','9次')[(i-93)%5]}"
                                         for i in range(93, 123)], width=17, state="readonly")
        wave.current(1)
        wave.pack(side="left")
        raw = ttk.Entry(line, width=10)
        raw.insert(0, "1000")
        raw.pack(side="left", padx=4)

        def inject_wave():
            a = 93 + wave.current()
            try:
                word = int(raw.get())
                self.dev.set_wave(a, word)
            except ValueError:
                wave_result.set("原字须为 0–65535 的整数")
                return
            old, sheet = wave_values(word)
            msg = f"地址 {a}  原字 {word}  旧链路 {old:.3f} mA  表格 {sheet:.2f}（单位待核）"
            wave_result.set(msg)
            self.write(msg)
            self.send(3, a, 1)

        button(line, "注入并对照", inject_wave)
        ttk.Label(body, textvariable=wave_result, width=64).pack(anchor="w", pady=6)
        button(row(body), "关闭", win.destroy)

    def check(self, box, key, index, label, width):
        var = tk.BooleanVar()
        mask = 1 << index
        self.checks.append((var, key, mask))
        ttk.Checkbutton(box, text=label, variable=var, width=width,
                        command=lambda: self.change(**{key: getattr(self.dev, key) ^ mask})).pack(side="left")

    def refresh(self):
        dev = self.dev
        for var, key, mask in self.checks:
            var.set(bool(getattr(dev, key) & mask))
        if isinstance(dev, Smoke):
            self.level.set(dev.level)
            level, faults = dev.status
            text = f"{LEVELS[level]}    故障 0x{faults:04X}    " + ("已静音" if dev.muted else "未静音")
            if dev.test:
                text += f"    测试中 {dev.test}"
        elif dev.replay:
            level, faults = dev.status
            text = (f"A {level:04X}   B {faults:04X}   候选 {len(list(candidates(*dev.status)))} 项"
                    f"   辅控 {dev.aggregate().hex(' ').upper()}")
        else:
            level, faults = dev.loops, dev.faults
            text = f"越限 0x{level:02X}    故障 0x{faults:04X}    辅控 {dev.aggregate().hex(' ').upper()}"
        self.connection.configure(text="模拟断线" if dev.online else "恢复通信")
        color = "#962d22" if level or faults else "#006657"
        if self.gateway and hasattr(self, "waiting") and self.waiting.winfo_exists():
            mode = self.runner.next_mode.get(self.device.get(), "ok")
            self.waiting.configure(text="下一条有效控制请求将使用 " + MODES[mode])
        self.summary.configure(text=f"{self.device.get()}   {'在线' if dev.online else '离线'}    "
                               f"{text}    复位/清警 {dev.resets} 次", fg=color if dev.online else "#7b4e04",
                               bg="#fce9e6" if level or faults else "#e2f3ee" if dev.online else "#fff1cd")

    def change(self, **values):
        self.runner.inject(self.device.get(), **values)
        self.refresh()
        self.write(self.summary.cget("text"))
        self.read()

    def toggle(self):
        self.change(online=not self.dev.online)

    def recover(self):
        if not isinstance(self.dev, Smoke) and self.dev.replay:
            self.change(alarm_a=0, alarm_b=0)
        else:
            self.change(faults=0, **({"level": 0} if isinstance(self.dev, Smoke) else {"loops": 0}))

    def read(self):
        if not isinstance(self.dev, Smoke):
            self.send(3, 0, 6)
            if self.dev.replay and self.dev.online:
                details = [f"{w}{i} → {field}（后缀 {suffix}）"
                           for w, i, suffix, field in candidates(*self.dev.status)]
                unknown = self.dev.alarm_b & 0xc0c0
                if unknown:
                    details.append(f"B 未定义位 0x{unknown:04X}")
                self.write("旧系统候选    " + ("、".join(details) or "无"))
        elif self.dev.profile == "申弘":
            self.send(3, 16, 4)
        else:
            self.send(4, 1, 4)
            if self.dev.profile == "V1.5":
                self.send(1, 8, 1)

    def arm(self):
        if self.gateway:
            self.runner.inject(self.device.get(), mode=list(MODES)[self.mode.current()])
            self.mode.current(0)
            self.refresh()

    def control(self, fc, address, value):
        if self.dev.online:
            self.runner.inject(self.device.get(), mode=list(MODES)[self.mode.current()], local=True)
        self.mode.current(0)
        self.send(fc, address, value)
        self.refresh()
        self.read()

    def send(self, fc, address, value):
        name = self.device.get()
        bus, slave = DEVICES[name]
        frame = request(slave, fc, address, value)
        meta = self.runner.receive(LINES[bus] + "down", frame, local=True)
        action = meta["action"]
        note = MODES.get(action, {"offline": "离线，无响应", "exception": "异常响应"}.get(action, ""))
        self.write(f"{name} #{meta['seq']} TX  {frame.hex(' ').upper()}  {note}")
        return self.flush(meta["seq"])

    def flush(self, seq=None):
        # 只返回本次本地请求对应的帧，排除同时出队的迟到或重复回执。
        reply = None
        for _, frame, meta in self.runner.due(local=True):
            if meta["seq"] == seq:
                reply = frame
            note = "重复" if meta["copy"] else "迟到" if meta["delay_ms"] else ""
            self.write(f"{meta['device']} #{meta['seq']} RX  {frame.hex(' ').upper()}  {note}")

        return reply

    def tick(self):
        if self.gateway:
            try:
                self.gateway.tick()
            except (ValueError, OSError) as exc:
                self.write(f"已停止网关联调，关闭窗口后重新连接。{exc}")
                self.gateway = None
                self.select()
            self.refresh()
        self.flush()
        self.root.after(30, self.tick)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int)
    parser.add_argument("--profile-a", choices=PROFILES, default="V1.5")
    parser.add_argument("--profile-b", choices=PROFILES, default="V1.5")
    parser.add_argument("--current-replay", action="store_true", help="C-A 启用旧系统状态字回放")
    args = parser.parse_args()
    runner = DeviceRunner(args.profile_a, args.profile_b, current_replay=args.current_replay)
    context = nullcontext()
    if args.port is not None:
        from gateway import Gateway, TraceRecorder
        path = TARGET / datetime.now().strftime("devices-%Y%m%d-%H%M%S-%f.jsonl")
        context = Gateway(args.port, "LIVE", TraceRecorder(path), runner=runner)
        print(path, flush=True)
    with context as gateway:
        root = tk.Tk()
        Panel(root, runner, gateway)
        root.mainloop()


if __name__ == "__main__":
    main()
