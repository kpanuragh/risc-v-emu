# Hardware modules and the RVD device language

RV Emu lets you plug extra hardware into the emulated machine without recompiling it. Each
piece of hardware is a **module**: a text file in **RVD**, a small hardware description
language. An `.rvd` file describes what the guest software sees and how the device behaves:
* registers and bit fields
* memory regions
* interrupt lines
* the parts a person interacts with (screen, touch panel, buttons, LEDs, sliders, keyboard)
* scripts that run when the guest reads or writes a register, or when the user touches the device

The idea is to model hardware the way a datasheet does: at the register level.
You can design a peripheral, write its driver in your OS, and test both together on your phone.

```
device "touch-lcd" {
    irq
    memory vram 320 * 240 * 2
    register CTRL @ 0x08 : rw reset 0b011 { ENABLE[0], BACKLIGHT[1], TOUCH_IRQ[2] }
    register TOUCH_X @ 0x14 : ro
    ...
    display screen { width 320 height 240 format rgb565 source vram touch }

    on touch(x, y, down) {
        TOUCH_X = x
        if CTRL.TOUCH_IRQ { irq.raise() }
    }
}
```

## Using modules

**In the app**
1. Go to **Machine → Hardware modules → Add module**, pick a built-in module or one of yours,
   set its parameters, and tap **Attach**. The machine resets.
2. Open the **Devices** tab to see screens (touch them), LEDs, buttons, sliders and a keyboard,
   plus live register values and the device log.
3. Use **New** to write a module, **Import** to load an `.rvd` file, and **Header** on an
   attached module to get a C header or assembly `.equ` list with its addresses.

**On a PC**
```sh
rvemu --list-modules
rvemu --module touch-lcd --display paint.elf                       # window with the screen; mouse = touch
rvemu --module my-board.rvd:LEDS=16 --module keyboard kernel.elf
rvemu --module touch-lcd --module gpio-board --module-header > hw.h
rvemu --module framebuffer --screenshot out.png --timeout 5 demo.elf
```

## Where modules appear

Modules are placed automatically in attach order:

| What | Where |
|------|-------|
| Register windows | from `0x1001_0000`, 4 KiB each (larger windows are aligned to their size) |
| Memory regions | from `0x3000_0000`, 64 KiB aligned |
| Interrupts | PLIC sources from 32 upwards |

Each module also gets a device tree node under `/soc`:
```
touch-lcd@10010000 {
    compatible = "rvemu,touch-lcd";
    reg = <0x0 0x10010000 0x0 0x1000>, <0x0 0x30000000 0x0 0x25800>;
    reg-names = "regs", "vram";
    interrupts = <32>;
    interrupt-parent = <&plic>;
    width = <320>; height = <240>;      /* from dt "..." lines */
};
```
An OS can discover the hardware from the device tree the way Linux does. A bare-metal program
can use the fixed addresses: the first module's registers are always at `0x10010000`.

## Language reference

Comments: `#`, `//` and `/* */`. Numbers: `42`, `0x2A`, `0b101010`, `'A'`, `64k`, `1m`.
Every value is a 64-bit integer.

### Declarations

```
device "name" {
    description "One line shown in the module list"
    compatible "vendor,device" [, "fallback"]   # device tree compatible (default "rvemu,<name>")

    param NAME = 320               # constant; the user can override it when attaching
    size 0x1000                    # register window size (default: 4 KiB if there are registers)
    irq [name]                     # one interrupt line; refer to it as irq (or by its name)

    memory NAME <bytes>            # memory region the guest can map (RAM-like, little endian)
    register NAME @ <offset> [: rw|ro|wo|w1c|w1s] [reset <value>] [width 8|16|32|64] ["description"]
        [{ FIELD[bit], FIELD[hi:lo], ... }]

    var NAME [= <init>]            # internal state (not visible to the guest)
    var NAME[<size>]               # internal array
    fifo NAME <depth>              # queue of values
    timer NAME                     # one-shot or periodic timer, driven by machine time

    display NAME { width W  height H  format F  source MEMORY  [offset O] [stride S] [enable EXPR] [touch] }
    button NAME ["Label"]
    led NAME ["Label"] [color red|green|blue|yellow|orange|white|"#rrggbb"] = EXPR
    slider NAME ["Label"] min A max B [init C]
    keyboard                       # receive key events (needs an "on key" handler)

    dt "property" = EXPR [, EXPR...]     # extra device tree property (numbers or "strings")

    on EVENT { statements }
}
```

**Register access types**

| Type | Guest read | Guest write |
|------|-----------|-------------|
| `rw` | value | stores the value |
| `ro` | value | ignored (scripts can still set it) |
| `wo` | 0 | stores the value (scripts see it) |
| `w1c` | value | each 1 bit **clears** that bit (typical interrupt status) |
| `w1s` | value | each 1 bit **sets** that bit |

Byte and halfword accesses inside a register work, as on real buses. Reads of offsets with no
register return 0, and writes to them are ignored.

**Display formats**

| Format | Pixels |
|--------|--------|
| `rgb565` | 2 bytes: `RRRRRGGG GGGBBBBB` |
| `xrgb8888` | 4 bytes: B, G, R, unused |
| `rgb888` | 3 bytes: R, G, B |
| `rgb332` | 1 byte |
| `gray8` | 1 byte |
| `mono1` | 1 bit per pixel, most significant bit first |

Pixel (x, y) is at `offset + y * stride + x * bytes_per_pixel`. `enable` switches the panel
on and off; when it is off the screen shows black.

### Events

| Event | Runs when | Variables |
|-------|-----------|-----------|
| `on reset` | the machine resets (after registers get their reset values) | |
| `on read REG` | the guest reads REG, **before** the value is returned, so the script can update it | |
| `on write REG` | the guest wrote REG, **after** the register was updated | `value` (new value; for w1c/w1s the bits written), `old` |
| `on touch [DISPLAY] (x, y, down)` | the user touches a display marked `touch` (also on moves) | `x`, `y`, `down` |
| `on key (code, down)` | a key is pressed or released (`keyboard` modules) | `code`, `down` |
| `on button NAME (down)` | a button is pressed or released | `down` |
| `on change SLIDER` | a slider moves | `value`, `old` (the slider name also holds the value) |
| `on timer NAME` | a timer expires | |

Key codes are Unicode for characters, plus 8 backspace, 9 tab, 10 enter, 27 escape, and
`0x100`–`0x103` for the arrows up/down/left/right.

### Statements

```
NAME = expr          REG = expr          REG.FIELD = expr       arr[i] = expr
MEM.u8[i] = expr     MEM.u16[i] = ...    MEM.u32[i] = ...       MEM.u64[i] = ...
bus.u32[addr] = expr                     # write guest physical memory (DMA)
x += 1   (also -= *= |= &= ^= <<= >>= >>>=)
if cond { ... } else if cond { ... } else { ... }
while cond { ... }                       # guarded against infinite loops
return
irq.raise()   irq.lower()   irq.set(level)
FIFO.push(v)  FIFO.clear()
TIMER.start(period_ns)   TIMER.once(delay_ns)   TIMER.stop()
MEM.fill(offset, length, byte)    MEM.copy(dst, src, length)
MEM.load(offset, bus_addr, length)   MEM.store(offset, bus_addr, length)   # DMA in/out
log("text ", expr, ...)                  # shown in the Devices tab / on stderr
```

`MEM.uN[i]` indexes elements: `vram.u16[i]` is the halfword at byte offset `2*i`.
`bus.uN[addr]` takes a byte address.

### Expressions

C operators with C precedence: `+ - * / % << >> >>> & | ^ ~ ! && || == != < <= > >= ?:`.
Comparisons are signed. Division by zero is reported in the log.

| Name | Meaning |
|------|---------|
| `REG`, `REG.FIELD` | register value, bit field |
| `PARAM`, `var`, `arr[i]`, slider name | values |
| `MEM.u8[i]` … `MEM.u64[i]`, `MEM.size` | memory region |
| `bus.u32[addr]` | guest physical memory |
| `FIFO.pop()`, `FIFO.peek()`, `FIFO.count`, `FIFO.empty`, `FIFO.full` | queue |
| `TIMER.running`, `BUTTON.pressed`, `irq.level` | state |
| `now_ns()` | machine time (deterministic in instruction-count mode) |
| `wall_ns()` | real time since 1970 |
| `rand()`, `min(a,b)`, `max(a,b)`, `abs(a)`, `clamp(v,lo,hi)` | helpers |

Errors are reported with line numbers when you check, save or attach a module. A run-time
error stops that one handler and is written to the device log; the machine keeps running.

## Built-in modules

| Module | What it is |
|--------|-----------|
| `touch-lcd` | 320×240 RGB565 LCD with touch, backlight, touch interrupt and a hardware fill command |
| `gpio-board` | 8 LEDs, 4 push buttons, press interrupts (w1c status) |
| `keyboard` | key event FIFO with interrupt |
| `sensors` | temperature and light sensors driven by sliders, over-temperature interrupt |
| `rtc` | real-time clock with alarm, register-compatible with Goldfish RTC (Linux `rtc-goldfish` driver) |
| `framebuffer` | 640×480 XRGB8888 `simple-framebuffer` (Linux simplefb/simpledrm can use it as a console) |

Their sources are in [`core/src/main/resources/rvemu/modules`](../core/src/main/resources/rvemu/modules)
and in the app (Add module → View source). They are good starting points for your own designs.

## Example: driving the touch LCD from assembly

See `touch_paint.s` (finger painting with PLIC interrupts) and `gpio_leds.s` (LED chaser with
buttons) in the app's examples. A minimal interrupt flow for a module on PLIC source 32:

```asm
    li   t0, 0x0C000000 + 4*32      # PLIC priority[32] = 1
    li   t1, 1
    sw   t1, 0(t0)
    li   t0, 0x0C002004             # enable sources 32..63 for M-mode (context 0)
    sw   t1, 0(t0)
    li   t0, 1 << 11                # mie.MEIE
    csrs mie, t0
    csrsi mstatus, 8                # mstatus.MIE
    # in the trap handler: lw a0, 0x0C200004 (claim) ... handle ... sw a0, 0x0C200004 (complete)
```
