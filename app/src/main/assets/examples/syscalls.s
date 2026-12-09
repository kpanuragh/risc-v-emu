# syscalls.s - Linux-style system calls (no OS needed).
#
# With "Linux-style syscalls" enabled (Machine tab) and no trap handler
# installed, ecall behaves like Linux on RISC-V:
#   a7 = 64 write(fd, buf, len)   a7 = 63 read(fd, buf, len)
#   a7 = 93 exit(code)
# Type your name in the Console tab when asked.

    .equ SYS_read,  63
    .equ SYS_write, 64
    .equ SYS_exit,  93

    .text
    .globl _start
_start:
    li      a0, 1
    la      a1, prompt
    li      a2, prompt_len
    li      a7, SYS_write
    ecall

    li      a0, 0               # stdin
    la      a1, buffer
    li      a2, 64
    li      a7, SYS_read        # blocks until a line arrives
    ecall
    mv      s0, a0              # bytes read

    li      a0, 1
    la      a1, hello
    li      a2, hello_len
    li      a7, SYS_write
    ecall

    li      a0, 1
    la      a1, buffer
    mv      a2, s0
    li      a7, SYS_write
    ecall

    li      a0, 0
    li      a7, SYS_exit
    ecall

    .section .rodata
prompt:  .ascii "What is your name? "
    .equ prompt_len, . - prompt
hello:   .ascii "Hello, "
    .equ hello_len, . - hello

    .bss
buffer:  .zero 64
