# float.s - the F and D extensions: compute sqrt(2) with Newton's method
# in double precision and print it with 12 decimals.
# Watch the FP registers in Debug -> Registers -> Float while stepping.

    .equ SYS_write, 64
    .equ SYS_exit,  93

    .text
    .globl _start
_start:
    li      t0, 1 << 13         # mstatus.FS = Initial: enable the FPU
    csrs    mstatus, t0

    la      t0, two
    fld     fa0, 0(t0)          # x = 2.0
    fmv.d   fa1, fa0            # guess
    la      t0, half
    fld     fa2, 0(t0)
    li      s0, 6
1:  fdiv.d  ft0, fa0, fa1       # 2 / guess
    fadd.d  ft0, ft0, fa1
    fmul.d  fa1, ft0, fa2       # guess = (guess + 2/guess) / 2
    addi    s0, s0, -1
    bnez    s0, 1b

    fsqrt.d ft1, fa0            # compare with the hardware sqrt

    # integer part
    fcvt.l.d a0, fa1, rtz
    call    print_u64
    li      a0, '.'
    call    putc
    # 12 fractional digits
    fcvt.d.l ft2, a0
    fcvt.l.d t0, fa1, rtz
    fcvt.d.l ft2, t0
    fsub.d  ft3, fa1, ft2
    la      t0, scale
    fld     ft4, 0(t0)
    fmul.d  ft3, ft3, ft4
    fcvt.lu.d a0, ft3, rtz
    call    print_u64
    li      a0, '\n'
    call    putc

    # Distance from fsqrt.d in units in the last place (ulps)
    la      a1, ulp_msg
    li      a2, ulp_len
    li      a0, 1
    li      a7, SYS_write
    ecall
    fmv.x.d t0, ft1
    fmv.x.d t1, fa1
    sub     a0, t0, t1
    bgez    a0, 2f
    neg     a0, a0
2:  call    print_u64
    li      a0, '\n'
    call    putc
    li      a0, 0
    li      a7, SYS_exit
    ecall

putc:
    addi    sp, sp, -16
    sb      a0, 0(sp)
    mv      a1, sp
    li      a2, 1
    li      a0, 1
    li      a7, SYS_write
    ecall
    addi    sp, sp, 16
    ret

print_u64:
    addi    sp, sp, -32
    addi    t1, sp, 31
    li      t2, 10
1:  remu    t3, a0, t2
    addi    t3, t3, '0'
    sb      t3, 0(t1)
    addi    t1, t1, -1
    divu    a0, a0, t2
    bnez    a0, 1b
    addi    a1, t1, 1
    addi    a2, sp, 32
    sub     a2, a2, a1
    li      a0, 1
    li      a7, SYS_write
    ecall
    addi    sp, sp, 32
    ret

    .section .rodata
    .align 3
two:   .double 2.0
half:  .double 0.5
scale: .double 1e12
ulp_msg: .ascii "ulps away from fsqrt.d (correctly rounded): "
    .equ ulp_len, . - ulp_msg
