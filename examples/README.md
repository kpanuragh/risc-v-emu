# Examples

## Assembly (built into the app)

The assembly examples live in [`app/src/main/assets/examples`](../app/src/main/assets/examples)
and are listed in the app under **Code → ⋮ → Examples**. The CLI runs them too:
`rvemu app/src/main/assets/examples/hello.s`.

| File | Shows | Boot mode |
|------|-------|-----------|
| `hello.s` | UART output, syscon power-off | M-mode |
| `syscalls.s` | Linux-style `read`/`write`/`exit` ecalls | M-mode |
| `fibonacci.s` | loops, calls, the stack, decimal printing | M-mode |
| `uart_echo.s` | polling UART input | M-mode |
| `timer_interrupt.s` | `mtvec` trap handler, CLINT timer interrupts | M-mode |
| `paging_sv39.s` | Sv39 page tables, dropping to S-mode, page faults | M-mode |
| `float.s` | F/D extensions | M-mode |
| `touch_paint.s` | frame buffer drawing, touch interrupts through the PLIC (attach `touch-lcd`) | M-mode |
| `gpio_leds.s` | LEDs and buttons on the `gpio-board` module | M-mode |
| `sbi_kernel.s` | S-mode kernel using SBI console, timer, shutdown | S-mode + SBI |

## C

Both use clang + lld (`sudo apt install clang lld llvm`); no GNU cross toolchain needed.
Copy the resulting `.elf` to your phone and open it from **Machine → Program**.

* [`c-baremetal`](c-baremetal): M-mode C program with a startup file, linker script, a tiny
  printf, CSR reads and the CLINT timer. `make run`
* [`c-sbi-kernel`](c-sbi-kernel): supervisor-mode kernel skeleton. It has a trap frame and
  C trap handler, SBI timer interrupts, exception recovery, and a little shell (`help`, `ticks`,
  `fault`, `ebreak`, `halt`). Select **S-mode + SBI** boot. `make run`

## Bigger systems

* **xv6-riscv** boots to its shell and passes `usertests`. See the top-level README for build
  flags.
* **OpenSBI / Linux** (not yet tested): the machine follows the QEMU `virt` layout and
  generates a device tree, so try loading `fw_jump.bin` as firmware and the kernel `Image` as the
  program (or use the built-in SBI with S-mode boot), with a root filesystem image as the virtio
  disk.
