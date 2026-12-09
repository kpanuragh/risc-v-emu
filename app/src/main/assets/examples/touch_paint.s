# touch_paint.s - finger painting on the touch-lcd hardware module.
#
# Setup: Machine tab -> Hardware modules -> add "touch-lcd" (as the first module),
# then Run and draw on the screen in the Devices tab. Tap the colour bar to pick a colour.
# CLI: rvemu --module touch-lcd --display touch_paint.s
#
# Shows: driving a memory-mapped frame buffer, and handling a device interrupt through the
# PLIC (enable source, claim, complete) in a machine-mode trap handler.

    .equ LCD,        0x10010000     # touch-lcd registers (first module)
    .equ VRAM,       0x30000000     # its frame buffer: 320 x 240, RGB565
    .equ LCD_IRQ,    32
    .equ CTRL,       0x08
    .equ STATUS,     0x0C
    .equ INT_STATUS, 0x10
    .equ TOUCH_X,    0x14
    .equ TOUCH_Y,    0x18
    .equ FILL_COLOR, 0x1C
    .equ CMD,        0x20
    .equ WIDTH,      320
    .equ BAR,        24             # height of the colour bar
    .equ PLIC,       0x0C000000

    .text
    .globl _start
_start:
    la      t0, trap
    csrw    mtvec, t0

    # Clear the screen with the LCD's fill command, then draw the colour bar.
    li      s0, LCD
    li      t0, 0x0841              # very dark grey
    sw      t0, FILL_COLOR(s0)
    li      t0, 1
    sw      t0, CMD(s0)
    call    draw_bar

    # PLIC: priority 1 for our source, enable it for context 0 (M-mode), threshold 0.
    li      t0, PLIC + 4 * LCD_IRQ
    li      t1, 1
    sw      t1, 0(t0)
    li      t0, PLIC + 0x2000 + (LCD_IRQ / 32) * 4
    li      t1, 1 << (LCD_IRQ % 32)
    sw      t1, 0(t0)
    li      t0, PLIC + 0x200000
    sw      zero, 0(t0)

    # LCD on, backlight on, touch interrupts on.
    li      t0, 0b111
    sw      t0, CTRL(s0)

    li      t0, 1 << 11             # mie.MEIE: machine external interrupts
    csrs    mie, t0
    csrsi   mstatus, 1 << 3         # mstatus.MIE
idle:
    wfi
    j       idle

# draw_bar: 8 colour swatches of 40 x BAR pixels across the top.
draw_bar:
    li      t0, 0                   # y
1:  li      t1, 0                   # x
2:  srli    t2, t1, 3               # x / 40 ~ (x >> 3) / 5
    li      t3, 5
    divu    t2, t2, t3
    slli    t2, t2, 1
    la      t3, palette
    add     t3, t3, t2
    lhu     t4, 0(t3)
    li      t5, WIDTH
    mul     t5, t5, t0
    add     t5, t5, t1
    slli    t5, t5, 1
    li      t6, VRAM
    add     t5, t5, t6
    sh      t4, 0(t5)
    addi    t1, t1, 1
    li      t5, WIDTH
    blt     t1, t5, 2b
    addi    t0, t0, 1
    li      t5, BAR
    blt     t0, t5, 1b
    ret

    .align 2
trap:
    addi    sp, sp, -64
    sd      t0, 0(sp)
    sd      t1, 8(sp)
    sd      t2, 16(sp)
    sd      t3, 24(sp)
    sd      t4, 32(sp)
    sd      t5, 40(sp)
    sd      t6, 48(sp)
    sd      s0, 56(sp)

    li      t0, PLIC + 0x200004     # claim
    lw      s0, 0(t0)
    li      t1, LCD_IRQ
    bne     s0, t1, done

    li      t6, LCD
    li      t1, 1
    sw      t1, INT_STATUS(t6)      # acknowledge in the device (write 1 to clear)
    lw      t1, STATUS(t6)
    beqz    t1, done                # finger lifted
    lw      t1, TOUCH_X(t6)
    lw      t2, TOUCH_Y(t6)

    li      t3, BAR
    bge     t2, t3, paint
    # Touch in the colour bar: pick the swatch's colour.
    srli    t3, t1, 3
    li      t4, 5
    divu    t3, t3, t4
    slli    t3, t3, 1
    la      t4, palette
    add     t4, t4, t3
    lhu     t4, 0(t4)
    la      t5, brush
    sh      t4, 0(t5)
    j       done

paint:                              # 5x5 brush centred on (t1, t2)
    la      t5, brush
    lhu     t5, 0(t5)
    addi    t3, t2, -2              # y
1:  addi    t4, t1, -2              # x
2:  li      t0, BAR
    blt     t3, t0, 3f              # keep off the colour bar
    li      t0, 240
    bge     t3, t0, 3f
    bltz    t4, 3f
    li      t0, WIDTH
    bge     t4, t0, 3f
    mul     t0, t3, t0
    add     t0, t0, t4
    slli    t0, t0, 1
    li      t6, VRAM
    add     t0, t0, t6
    sh      t5, 0(t0)
3:  addi    t4, t4, 1
    addi    t0, t1, 3
    blt     t4, t0, 2b
    addi    t3, t3, 1
    addi    t0, t2, 3
    blt     t3, t0, 1b

done:
    li      t0, PLIC + 0x200004     # complete
    sw      s0, 0(t0)
    ld      t0, 0(sp)
    ld      t1, 8(sp)
    ld      t2, 16(sp)
    ld      t3, 24(sp)
    ld      t4, 32(sp)
    ld      t5, 40(sp)
    ld      t6, 48(sp)
    ld      s0, 56(sp)
    addi    sp, sp, 64
    mret

    .data
brush:   .half 0xFFFF
palette: .half 0xFFFF, 0xF800, 0xFD20, 0xFFE0, 0x07E0, 0x07FF, 0x001F, 0xF81F
