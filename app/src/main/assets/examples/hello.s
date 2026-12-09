# hello.s - the classic: print a string on the UART, then power off.
#
# Runs in machine mode (Machine tab -> Boot mode: M-mode).
# The UART is a 16550 at 0x10000000: write a byte to offset 0 (THR)
# once bit 5 (THRE) of the line status register (offset 5) is set.
# Writing 0x5555 to the syscon at 0x100000 powers the machine off.

    .equ UART_BASE, 0x10000000
    .equ SYSCON,    0x100000

    .text
    .globl _start
_start:
    la      a0, message
    call    puts

    li      t0, SYSCON
    li      t1, 0x5555          # power off
    sw      t1, 0(t0)
1:  wfi
    j       1b

# puts(a0 = NUL-terminated string)
puts:
    li      t0, UART_BASE
1:  lbu     t1, 0(a0)
    beqz    t1, 3f
2:  lbu     t2, 5(t0)           # LSR
    andi    t2, t2, 0x20        # THRE?
    beqz    t2, 2b
    sb      t1, 0(t0)
    addi    a0, a0, 1
    j       1b
3:  ret

    .section .rodata
message:
    .asciz  "Hello from RISC-V!\n"
