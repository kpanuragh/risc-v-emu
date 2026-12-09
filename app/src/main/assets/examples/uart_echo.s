# uart_echo.s - interactive UART driver: polls the receive buffer and
# echoes what you type, upper-casing letters. Type in the Console tab.
# Press Ctrl-D (^D) to quit.

    .equ UART,   0x10000000
    .equ SYSCON, 0x100000

    .text
    .globl _start
_start:
    la      a0, banner
    call    puts
loop:
    call    getc
    li      t0, 4               # ^D
    beq     a0, t0, quit
    li      t0, 13              # CR -> LF
    bne     a0, t0, 1f
    li      a0, 10
1:  li      t0, 'a'
    blt     a0, t0, 2f
    li      t0, 'z'
    bgt     a0, t0, 2f
    addi    a0, a0, -32         # to upper case
2:  call    putc
    j       loop
quit:
    la      a0, bye
    call    puts
    li      t0, SYSCON
    li      t1, 0x5555
    sw      t1, 0(t0)
    j       .

# getc() -> a0: wait for LSR.DR (bit 0), then read RBR
getc:
    li      t0, UART
1:  lbu     t1, 5(t0)
    andi    t1, t1, 1
    beqz    t1, 1b
    lbu     a0, 0(t0)
    ret

putc:
    li      t0, UART
1:  lbu     t1, 5(t0)
    andi    t1, t1, 0x20
    beqz    t1, 1b
    sb      a0, 0(t0)
    ret

puts:
    mv      a1, ra
    mv      a2, a0
1:  lbu     a0, 0(a2)
    beqz    a0, 2f
    call    putc
    addi    a2, a2, 1
    j       1b
2:  mv      ra, a1
    ret

    .section .rodata
banner: .asciz "UART echo. Type something (^D to quit):\n"
bye:    .asciz "\nBye!\n"
