# paging_sv39.s - turn on virtual memory.
#
# Runs in M-mode boot. Builds an Sv39 page table with:
#   * an identity mapping of RAM (1 GiB gigapage at 0x80000000)
#   * the UART identity-mapped (gigapage 0x00000000)
#   * a 4 KiB page at virtual 0x40000000 aliasing the "shared" buffer
# then drops to S-mode with satp set, writes through the alias and
# reads the value back through the identity mapping.
# Finally it touches an unmapped address to show a page fault.
# Inspect satp and walk the tables in Debug -> Memory (Physical).

    .equ UART,   0x10000000
    .equ SYSCON, 0x100000
    .equ PTE_V, 1
    .equ PTE_R, 2
    .equ PTE_W, 4
    .equ PTE_X, 8
    .equ PTE_A, 0x40
    .equ PTE_D, 0x80
    .equ ALIAS, 0x40000000

    .text
    .globl _start
_start:
    la      sp, stack_top
    # --- root table (level 2): index = VA[38:30]
    la      s0, root_pt
    # entry 0: 0x00000000 gigapage (devices), RW
    li      t0, (0 >> 12) << 10 | PTE_V | PTE_R | PTE_W | PTE_A | PTE_D
    sd      t0, 0(s0)
    # entry 2: 0x80000000 gigapage (RAM), RWX
    li      t0, (0x80000000 >> 12) << 10 | PTE_V | PTE_R | PTE_W | PTE_X | PTE_A | PTE_D
    sd      t0, 16(s0)
    # entry 1: 0x40000000 -> pointer to level-1 table
    la      t1, l1_pt
    srli    t1, t1, 12
    slli    t1, t1, 10
    ori     t1, t1, PTE_V
    sd      t1, 8(s0)
    # level 1 entry 0 -> level 0 table
    la      t2, l0_pt
    srli    t2, t2, 12
    slli    t2, t2, 10
    ori     t2, t2, PTE_V
    la      t1, l1_pt
    sd      t2, 0(t1)
    # level 0 entry 0 -> the shared page (RW leaf)
    la      t3, shared
    srli    t3, t3, 12
    slli    t3, t3, 10
    ori     t3, t3, PTE_V | PTE_R | PTE_W | PTE_A | PTE_D
    la      t2, l0_pt
    sd      t3, 0(t2)

    # --- satp = MODE Sv39 (8) | PPN(root)
    srli    t0, s0, 12
    li      t1, 8 << 60
    or      t0, t0, t1
    csrw    satp, t0
    sfence.vma

    # Delegate page faults to S-mode so the kernel can handle them.
    li      t0, (1 << 12) | (1 << 13) | (1 << 15)
    csrw    medeleg, t0
    la      t0, s_trap
    csrw    stvec, t0
    la      t0, m_trap
    csrw    mtvec, t0

    # Permit S-mode to use the whole physical address space (PMP).
    li      t0, -1
    csrw    pmpaddr0, t0
    li      t0, 0x1F            # NAPOT, RWX
    csrw    pmpcfg0, t0

    # mret into S-mode at s_main
    li      t0, 3 << 11
    csrc    mstatus, t0
    li      t0, 1 << 11         # MPP = S
    csrs    mstatus, t0
    la      t0, s_main
    csrw    mepc, t0
    mret

s_main:
    la      a0, msg_on
    call    puts
    li      t0, ALIAS
    li      t1, 0x1234ABCD
    sw      t1, 0(t0)           # write through the alias...
    la      t2, shared
    lw      t3, 0(t2)           # ...read through the identity map
    bne     t1, t3, fail
    la      a0, msg_alias
    call    puts

    li      t0, 0x7f000000      # not mapped: load page fault
    ld      t1, 0(t0)
    la      a0, msg_back
    call    puts
    li      t0, SYSCON
    li      t1, 0x5555
    sw      t1, 0(t0)
    j       .
fail:
    la      a0, msg_fail
    call    puts
    j       .

    .align 2
s_trap:
    csrr    t5, scause
    csrr    t6, stval
    la      a0, msg_fault
    call    puts
    csrr    t0, sepc
    addi    t0, t0, 4
    csrw    sepc, t0
    sret

    .align 2
m_trap:                         # anything reaching M-mode is unexpected
    la      a0, msg_mtrap
    call    puts
    li      t0, SYSCON
    li      t1, 0x3333
    sw      t1, 0(t0)
    j       .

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
msg_on:    .asciz "Sv39 enabled, running in S-mode with virtual memory\n"
msg_alias: .asciz "wrote via VA 0x40000000, read back via identity map: OK\n"
msg_fault: .asciz "page fault caught by S-mode handler (scause in t5, stval in t6)\n"
msg_back:  .asciz "resumed after the fault. Bye!\n"
msg_fail:  .asciz "alias mismatch!\n"
msg_mtrap: .asciz "unexpected trap into M-mode\n"

    .bss
    .align 12
root_pt: .zero 4096
l1_pt:   .zero 4096
l0_pt:   .zero 4096
shared:  .zero 4096
stack:   .zero 4096
stack_top:
