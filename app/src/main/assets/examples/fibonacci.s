# fibonacci.s - loops, calls and printing numbers in decimal.
# Prints the first 50 Fibonacci numbers using 64-bit arithmetic.
# Try: set a breakpoint on "print_u64" in the Debug -> Code view.

    .equ SYS_write, 64
    .equ SYS_exit,  93

    .text
    .globl _start
_start:
    li      s0, 0               # fib(n)
    li      s1, 1               # fib(n+1)
    li      s2, 0               # n
    li      s3, 50
loop:
    mv      a0, s2
    call    print_u64
    la      a0, sep
    call    print_str
    mv      a0, s0
    call    print_u64
    la      a0, newline
    call    print_str

    add     t0, s0, s1
    mv      s0, s1
    mv      s1, t0
    addi    s2, s2, 1
    blt     s2, s3, loop

    li      a0, 0
    li      a7, SYS_exit
    ecall

# print_u64(a0): unsigned decimal
print_u64:
    addi    sp, sp, -32
    addi    t1, sp, 31          # build digits backwards
    li      t2, 10
1:  remu    t3, a0, t2
    addi    t3, t3, '0'
    sb      t3, 0(t1)
    addi    t1, t1, -1
    divu    a0, a0, t2
    bnez    a0, 1b
    addi    a1, t1, 1           # buf
    addi    a2, sp, 32
    sub     a2, a2, a1          # len
    li      a0, 1
    li      a7, SYS_write
    ecall
    addi    sp, sp, 32
    ret

# print_str(a0): NUL-terminated string
print_str:
    mv      a1, a0
    mv      t0, a0
1:  lbu     t1, 0(t0)
    beqz    t1, 2f
    addi    t0, t0, 1
    j       1b
2:  sub     a2, t0, a1
    li      a0, 1
    li      a7, SYS_write
    ecall
    ret

    .section .rodata
sep:     .asciz ": "
newline: .asciz "\n"
