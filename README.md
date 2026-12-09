# RV Emu: a RISC-V emulator for Android

A complete **RV64GC** (RV64IMAFDC) system emulator for Android phones and tablets.
You can write and assemble RISC-V assembly on the device, run bare-metal programs, boot
your own operating system kernel, and debug all of it. The emulator has a built-in debugger
and also speaks the GDB remote protocol.

The emulator core is plain Kotlin/JVM, so the same engine also runs on a desktop as a
command-line tool (`rvemu`), which helps when developing on a PC.

## What it can do

* **CPU**: RV64IMAFDC + Zicsr, Zifencei, Zicntr, Sstc, Svadu. It has machine, supervisor and
  user modes, an Sv39/Sv48 MMU with hardware A/D updates, PMP CSRs, Sdtrig CSRs (no triggers), and IEEE-754 single and
  double precision with exact flags and all rounding modes.
* **Verified**:
  * All 246 tests of the official [riscv-tests](https://github.com/riscv-software-src/riscv-tests)
    ISA suite pass: rv64ui/um/ua/uc/uf/ud/mi/si, both physical (`-p`) and virtual-memory (`-v`).
  * CI runs them on every push.
  * The unmodified MIT **xv6-riscv** kernel boots to its shell and passes `usertests`.
* **Machine**: QEMU `virt`-compatible layout, so existing kernels and linker scripts work:
  * 16550 UART
  * CLINT
  * PLIC
  * virtio-mmio block device
  * syscon (power off / reboot)
  * a generated device tree passed in `a1`
* **Boot modes**:
  * *M-mode* (bare metal from 0x80000000).
  * *S-mode with a built-in SBI* (kernel at 0x80200000, like OpenSBI's `fw_jump`). The SBI
    implements v2.0 base, TIME, IPI, RFENCE, HSM, SRST and DBCN, plus the legacy console.
  * Or load your own firmware.
* **Assembler**: GNU `as` syntax, with:
  * pseudo-instructions (`li`, `la`, `call`, `tail`, branches…)
  * `%hi/%lo/%pcrel_hi/%pcrel_lo`
  * numeric local labels (`1:`/`1b`/`1f`)
  * `.text/.data/.rodata/.bss`
  * data directives
  * `.equ`
  * errors reported per line

  Its output is byte-identical to LLVM's assembler for the whole base ISA.
* **Debugger**:
  * breakpoints, single step, step over
  * register view (integer and FP, changed values highlighted, editable)
  * disassembly with symbols
  * memory viewer (virtual or physical)
  * decoded CSRs
  * a clear message on unhandled traps, e.g. "load page fault at pc=… in my_func+0x10"
* **Pluggable hardware modules**: describe a peripheral in **RVD**, a small hardware
  description language, and plug it in at run time, with no rebuild.
  * The language covers registers and bit fields, memory, interrupts, behaviour scripts, and a
    screen, touch panel, buttons, LEDs, sliders or keyboard the user can interact with.
  * Modules get addresses, interrupt lines and device tree nodes automatically.
  * Built-in modules: touch LCD, GPIO LED/button board, keyboard, sensors, RTC (Goldfish) and a
    Linux `simple-framebuffer`.
  * See [docs/hardware-modules.md](docs/hardware-modules.md).
* **GDB stub**: debug from `gdb` / `gdb-multiarch` on a PC over Wi-Fi or `adb forward`.
* **Conveniences for learning**:
  * Linux-style `read`/`write`/`exit` ecalls for programs without a trap handler.
  * HTIF `tohost`.
  * A deterministic timer mode.
  * `sp` preset to a usable stack.

## The Android app

| Tab | |
|-----|---|
| **Code** | Assembly editor with syntax highlighting, line numbers, and error markers. Toolbar: Build (assemble), Run (assemble + reset + run). Menu: open/save files, built-in examples, export the assembled binary. While debugging, the current line is highlighted. |
| **Console** | VT100 terminal attached to the UART. Raw-key mode sends each keystroke as you type it, and a key row has Esc, Tab, Ctrl-C/D/Z and the arrows. Line mode sends a whole line at once. |
| **Devices** | Attached hardware modules: their screens (touch them), LEDs, buttons, sliders, keyboard, live registers and device log |
| **Debug** | Registers, Code (tap a line to set a breakpoint), Memory, CSRs |
| **Machine** | Open ELF/raw programs, firmware and disk images. Set RAM size, boot mode, timer mode, syscall emulation and the kernel command line. Start the GDB server. Memory map reference. |

The top bar shows the machine state and MIPS, with Run/Pause, Step, Step over and Reset.

**Get the APK** from the build artifacts of the latest
[GitHub Actions run](../../actions) (`rvemu-apk`), or from a release.
To build it yourself, run `./gradlew :app:assembleDebug`; you need the Android SDK and JDK 17.
The app runs on Android 8.0 (API 26) and newer.

### Workflow: building an OS on the phone

1. Write assembly in **Code**, or cross-compile C on a PC (see [`examples/`](examples)) and
   copy the ELF to the phone.
2. In **Machine**, pick the boot mode (bare-metal M-mode or S-mode with SBI) and open the ELF.
   Attach a disk image if your kernel has a file system.
3. Run it, interact in **Console**, and break into the debugger whenever you like. You can
   also attach `gdb` from a PC for source-level debugging.

## Memory map

| Address | Device |
|---------|--------|
| `0x0000_1000` | Boot ROM (reset vector; sets `a0`=hartid, `a1`=DTB, jumps to the entry) |
| `0x0010_0000` | syscon / sifive_test: write `0x5555` power off, `0x3333 \| code<<16` fail, `0x7777` reboot |
| `0x0200_0000` | CLINT: `msip` +0x0, `mtimecmp` +0x4000, `mtime` +0xBFF8 (10 MHz) |
| `0x0C00_0000` | PLIC: 1 hart, context 0 = M, context 1 = S |
| `0x1000_0000` | UART 16550, IRQ 10 |
| `0x1000_1000` | virtio-mmio v2 block device, IRQ 1 |
| `0x1001_0000` | Hardware module registers (attach order), PLIC IRQs from 32 |
| `0x3000_0000` | Hardware module memory (frame buffers…) |
| `0x8000_0000` | RAM (16–512 MiB); device tree at the top |

## System call emulation

These apply when the trap would go to M-mode and `mtvec` is 0 (no handler installed).
They are enabled by default and can be turned off in Machine settings.

| `a7` | Call |
|------|------|
| 63 | `read(fd=0, buf, len)`: blocks until UART input arrives, returns at newline |
| 64 | `write(fd=1/2, buf, len)` |
| 93 / 94 | `exit(code)` / `exit_group` |
| 57 | `close` (no-op), 214 `brk` (returns the argument) |

## Built-in SBI

| Extension | Functions |
|-----------|-----------|
| Legacy (0x00–0x08) | set_timer, console_putchar, console_getchar, clear_ipi, send_ipi, remote fences, shutdown |
| BASE 0x10 | spec version (2.0), impl id/version, probe, mvendorid/marchid/mimpid |
| TIME | set_timer |
| IPI, RFENCE | send_ipi, fence.i / sfence.vma (single hart) |
| HSM | hart_start/stop/get_status/suspend |
| SRST | system_reset (shutdown / reboot) |
| DBCN | console write, read, write_byte |

## Desktop CLI

```sh
./gradlew :cli:installDist
cli/build/install/rvemu/bin/rvemu hello.s                 # assemble and run
cli/build/install/rvemu/bin/rvemu --sbi kernel.elf        # S-mode kernel with built-in SBI
cli/build/install/rvemu/bin/rvemu --gdb 1234 prog.elf     # wait for gdb
cli/build/install/rvemu/bin/rvemu --disasm prog.elf
cli/build/install/rvemu/bin/rvemu --module touch-lcd --display paint.s   # window with the LCD
cli/build/install/rvemu/bin/rvemu --help
```

The exit code follows the guest's exit code (syscall `exit`, syscon, or HTIF), so it can drive
test suites.

## Debugging with GDB

Enable the GDB server in **Machine**, or use `rvemu --gdb 1234` on a PC. Then:

```sh
gdb-multiarch kernel.elf      # or riscv64-unknown-elf-gdb
(gdb) target remote <phone-ip>:1234     # or: adb forward tcp:1234 tcp:1234; target remote :1234
(gdb) break main
(gdb) continue
```

Supported: registers (including FP and CSRs via the target description), memory, software
breakpoints, single step, continue, Ctrl-C, `monitor reset`, and `monitor info`.

## Running xv6-riscv

xv6 builds with clang/lld. The only changes needed are linker flags:

```sh
git clone https://github.com/mit-pdos/xv6-riscv && cd xv6-riscv
make TOOLPREFIX=x CC="clang --target=riscv64-unknown-elf -Wno-unused-command-line-argument -Wno-unknown-warning-option" \
     LD=ld.lld OBJCOPY=llvm-objcopy OBJDUMP=llvm-objdump \
     LDFLAGS="-z max-page-size=4096 --no-rosegment -e start" kernel/kernel fs.img
rvemu --disk fs.img kernel/kernel
```

If mkfs complains that a user program is too large, run `llvm-strip user/_*` and rebuild
`fs.img`.
On the phone, open `kernel/kernel` as the program in M-mode, attach `fs.img` as the disk, and run.

## Project layout

```
core/      emulator engine (CPU, MMU, FPU, devices, assembler, disassembler, GDB stub), plain Kotlin/JVM
cli/       desktop command-line runner
app/       Android app (Jetpack Compose)
examples/  C bare-metal program and S-mode kernel skeleton
scripts/   riscv-tests build script (clang/lld)
```

Run the tests with `./gradlew :core:test`. To include the ISA suite, build it with
`scripts/build-riscv-tests.sh <riscv-tests> <out>` and set `RISCV_TESTS_DIR=<out>`.
