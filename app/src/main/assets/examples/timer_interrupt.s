# timer_interrupt.s - machine-mode trap handler + CLINT timer interrupts.
#
# Shows the core of every OS scheduler: program mtimecmp, enable
# mie.MTIE and mstatus.MIE, and handle the interrupt in mtvec.
# The CLINT timer runs at 10 MHz: 10_000_000 ticks = 1 second.

    .equ UART,      0x10000000
    .equ SYSCON,    0x100000
    .equ MTIMECMP,  0x2004000
    .equ MTIME,     0x200BFF8
    .equ INTERVAL,  5000000     # 0.5 s

    .text
    .globl _start
_start:
    la      sp, stack_top
    la      t0, trap_vector
    csrw    mtvec, t0

    call    schedule_next
    li      t0, 1 << 7          # MTIE
    csrs    mie, t0
    csrsi   mstatus, 1 << 3     # MIE

    la      a0, msg_start
    call    puts
idle:
    wfi                         # sleep until the next interrupt
    la      t0, ticks
    ld      t1, 0(t0)
    li      t2, 10
    blt     t1, t2, idle

    la      a0, msg_done
    call    puts
    li      t0, SYSCON
    li      t1, 0x5555
    sw      t1, 0(t0)
    j       idle

schedule_next:
    li      t0, MTIME
    ld      t1, 0(t0)
    li      t2, INTERVAL
    add     t1, t1, t2
    li      t0, MTIMECMP
    sd      t1, 0(t0)
    ret

    .align 2                    # mtvec needs 4-byte alignment
trap_vector:
    addi    sp, sp, -32
    sd      ra, 0(sp)
    sd      a0, 8(sp)
    sd      t0, 16(sp)
    sd      t1, 24(sp)

    csrr    t0, mcause
    bgez    t0, not_interrupt   # interrupts have the top bit set

    call    schedule_next       # also clears the pending timer
    la      t0, ticks
    ld      t1, 0(t0)
    addi    t1, t1, 1
    sd      t1, 0(t0)
    la      a0, msg_tick
    call    puts
    j       trap_done

not_interrupt:
    la      a0, msg_exc
    call    puts
    csrr    t0, mepc
    addi    t0, t0, 4           # skip the faulting instruction
    csrw    mepc, t0

trap_done:
    ld      ra, 0(sp)
    ld      a0, 8(sp)
    ld      t0, 16(sp)
    ld      t1, 24(sp)
    addi    sp, sp, 32
    mret

puts:
    li      t0, UART
1:  lbu     t1, 0(a0)
    beqz    t1, 3f
2:  lbu     t2, 5(t0)
    andi    t2, t2, 0x20
    beqz    t2, 2b
    sb      t1, 0(t0)
    addi    a0, a0, 1
    j       1b
3:  ret

    .section .rodata
msg_start: .asciz "Timer armed, waiting for 10 ticks...\n"
msg_tick:  .asciz "tick\n"
msg_exc:   .asciz "unexpected exception\n"
msg_done:  .asciz "Done.\n"

    .data
ticks:  .dword 0

    .bss
    .align 4
stack:  .zero 4096
stack_top:
