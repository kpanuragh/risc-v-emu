# gpio_leds.s - a "Knight Rider" light chaser on the gpio-board hardware module.
#
# Setup: Machine tab -> Hardware modules -> add "gpio-board" (as the first module),
# then Run and watch the LEDs in the Devices tab.
# Hold button A to speed up, B to slow down; press D to stop (polled, no interrupts).

    .equ GPIO, 0x10010000           # gpio-board registers (first module)
    .equ OUT,  0x00
    .equ IN,   0x04
    .equ SYSCON, 0x100000
    .equ MTIME, 0x200BFF8           # 10 MHz timer

    .text
    .globl _start
_start:
    li      s0, GPIO
    li      s1, 1                   # LED pattern
    li      s2, 1                   # direction: 1 = left, 0 = right
    li      s3, 800000              # delay in timer ticks (80 ms)
loop:
    sw      s1, OUT(s0)

    lw      t0, IN(s0)
    andi    t1, t0, 8               # D: stop
    bnez    t1, stop
    andi    t1, t0, 1               # A: faster
    beqz    t1, 1f
    li      t2, 100000
    ble     s3, t2, 1f
    srli    s3, s3, 1
    srli    t3, s3, 2
    add     s3, s3, t3              # * 0.625 overall per step held
1:  andi    t1, t0, 2               # B: slower
    beqz    t1, 2f
    li      t2, 4000000
    bge     s3, t2, 2f
    srli    t3, s3, 2
    add     s3, s3, t3              # * 1.25
2:
    # wait s3 ticks
    li      t0, MTIME
    ld      t1, 0(t0)
    add     t1, t1, s3
3:  ld      t2, 0(t0)
    blt     t2, t1, 3b

    # move the light
    beqz    s2, right
    slli    s1, s1, 1
    li      t0, 0x80
    bne     s1, t0, loop
    li      s2, 0
    j       loop
right:
    srli    s1, s1, 1
    li      t0, 1
    bne     s1, t0, loop
    li      s2, 1
    j       loop

stop:
    sw      zero, OUT(s0)
    li      t0, SYSCON
    li      t1, 0x5555
    sw      t1, 0(t0)
    j       .
