/* Entry point: runs in M-mode at 0x80000000, a0 = hartid, a1 = DTB. */
    .section .text.start
    .globl _start
_start:
    la      sp, __stack_top
    /* Clear .bss */
    la      t0, __bss_start
    la      t1, __bss_end
1:  bgeu    t0, t1, 2f
    sd      zero, 0(t0)
    addi    t0, t0, 8
    j       1b
2:  call    main
    /* main returned: power off with its exit code */
    li      t0, 0x100000
    beqz    a0, 3f
    slli    a0, a0, 16
    li      t2, 0x3333          /* FAIL | code << 16 */
    or      a0, a0, t2
    sw      a0, 0(t0)
3:  li      t1, 0x5555
    sw      t1, 0(t0)
4:  wfi
    j       4b
