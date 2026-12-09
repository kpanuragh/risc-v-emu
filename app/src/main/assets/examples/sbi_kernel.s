# sbi_kernel.s - a tiny supervisor-mode kernel that uses the SBI.
#
# Set Machine tab -> Boot mode: "S-mode + SBI", then Run.
# The built-in SBI (like OpenSBI) owns M-mode. The kernel starts at
# 0x80200000 in S-mode with a0 = hartid and a1 = device tree address.
# It prints via the SBI debug console, takes supervisor timer interrupts
# through sbi_set_timer, and shuts down with the SRST extension.

    .equ SBI_EXT_TIME, 0x54494D45
    .equ SBI_EXT_DBCN, 0x4442434E
    .equ SBI_EXT_SRST, 0x53525354
    .equ SBI_EXT_BASE, 0x10

    .text
    .globl _start
_start:
    la      sp, stack_top
    mv      s0, a0              # hartid
    mv      s1, a1              # dtb

    la      a0, msg_hello
    call    print

    # sbi_get_spec_version()
    li      a7, SBI_EXT_BASE
    li      a6, 0
    ecall
    mv      s2, a1
    la      a0, msg_spec
    call    print
    srli    a0, s2, 24
    call    print_dec
    li      a0, '.'
    call    putchar
    li      t0, 0xFFFFFF
    and     a0, s2, t0
    call    print_dec
    li      a0, '\n'
    call    putchar

    la      a0, msg_dtb
    call    print
    mv      a0, s1
    call    print_hex
    li      a0, '\n'
    call    putchar

    # Enable supervisor timer interrupts.
    la      t0, strap
    csrw    stvec, t0
    li      t0, 1 << 5          # STIE
    csrs    sie, t0
    csrsi   sstatus, 1 << 1     # SIE
    call    arm_timer

1:  wfi
    la      t0, ticks
    ld      t0, 0(t0)
    li      t1, 5
    blt     t0, t1, 1b

    la      a0, msg_bye
    call    print
    # sbi_system_reset(SHUTDOWN, NO_REASON)
    li      a7, SBI_EXT_SRST
    li      a6, 0
    li      a0, 0
    li      a1, 0
    ecall
    j       .

arm_timer:
    rdtime  t0
    li      t1, 10000000        # +1 s at 10 MHz
    add     a0, t0, t1
    li      a7, SBI_EXT_TIME
    li      a6, 0
    ecall
    ret

    .align 2
strap:
    addi    sp, sp, -48
    sd      ra, 0(sp)
    sd      a0, 8(sp)
    sd      a1, 16(sp)
    sd      a6, 24(sp)
    sd      a7, 32(sp)
    sd      t0, 40(sp)
    call    arm_timer           # re-arming clears sip.STIP
    la      t0, ticks
    ld      a0, 0(t0)
    addi    a0, a0, 1
    sd      a0, 0(t0)
    la      a0, msg_tick
    call    print
    ld      ra, 0(sp)
    ld      a0, 8(sp)
    ld      a1, 16(sp)
    ld      a6, 24(sp)
    ld      a7, 32(sp)
    ld      t0, 40(sp)
    addi    sp, sp, 48
    sret

# print(a0 = string) via sbi_debug_console_write(len, addr_lo, addr_hi)
print:
    mv      t0, a0
1:  lbu     t1, 0(t0)
    beqz    t1, 2f
    addi    t0, t0, 1
    j       1b
2:  sub     t0, t0, a0
    mv      a1, a0
    mv      a0, t0
    li      a2, 0
    li      a7, SBI_EXT_DBCN
    li      a6, 0
    ecall
    ret

# putchar(a0) via sbi_debug_console_write_byte
putchar:
    li      a7, SBI_EXT_DBCN
    li      a6, 2
    ecall
    ret

print_dec:
    addi    sp, sp, -48
    sd      ra, 40(sp)
    addi    t2, sp, 32
    sb      zero, 0(t2)
    li      t3, 10
1:  addi    t2, t2, -1
    remu    t4, a0, t3
    addi    t4, t4, '0'
    sb      t4, 0(t2)
    divu    a0, a0, t3
    bnez    a0, 1b
    mv      a0, t2
    call    print
    ld      ra, 40(sp)
    addi    sp, sp, 48
    ret

print_hex:
    addi    sp, sp, -48
    sd      ra, 40(sp)
    li      t2, '0'
    sb      t2, 0(sp)
    li      t2, 'x'
    sb      t2, 1(sp)
    li      t3, 60
    addi    t5, sp, 2
1:  srl     t4, a0, t3
    andi    t4, t4, 15
    la      t6, hexdigits
    add     t6, t6, t4
    lbu     t4, 0(t6)
    sb      t4, 0(t5)
    addi    t5, t5, 1
    addi    t3, t3, -4
    bgez    t3, 1b
    sb      zero, 0(t5)
    mv      a0, sp
    call    print
    ld      ra, 40(sp)
    addi    sp, sp, 48
    ret

    .section .rodata
msg_hello: .asciz "sbi_kernel: hello from S-mode\n"
msg_spec:  .asciz "SBI spec version "
msg_dtb:   .asciz "device tree at "
msg_tick:  .asciz "timer tick (via SBI)\n"
msg_bye:   .asciz "shutting down via SBI SRST\n"
hexdigits: .ascii "0123456789abcdef"

    .data
ticks: .dword 0

    .bss
    .align 4
stack: .zero 8192
stack_top:
