/*
 * A minimal supervisor-mode kernel skeleton:
 *  - console output and input through the SBI
 *  - a C trap handler for interrupts and exceptions
 *  - a periodic timer interrupt (sbi_set_timer + sstatus.SIE/sie.STIE)
 *  - a tiny command shell
 * Extend it: add a page allocator, Sv39 page tables, user mode processes...
 */
#include <stdarg.h>
#include <stdint.h>
#include "sbi.h"

#define TIMEBASE 10000000UL   /* timebase-frequency from the device tree */

struct trapframe { uint64_t x[32]; };

static volatile uint64_t ticks;

static void putc(char c) { if (c == '\n') sbi_putchar('\r'); sbi_putchar(c); }
static void puts(const char *s) { while (*s) putc(*s++); }

static void putnum(uint64_t v, int base) {
    char b[24]; int i = 0;
    do { b[i++] = "0123456789abcdef"[v % base]; v /= base; } while (v);
    while (i) putc(b[--i]);
}

static void kprintf(const char *f, ...) {
    va_list ap; va_start(ap, f);
    for (; *f; f++) {
        if (*f != '%') { putc(*f); continue; }
        switch (*++f) {
        case 'd': putnum(va_arg(ap, uint64_t), 10); break;
        case 'x': puts("0x"); putnum(va_arg(ap, uint64_t), 16); break;
        case 's': puts(va_arg(ap, const char *)); break;
        default: putc(*f);
        }
    }
    va_end(ap);
}

#define csr_read(n) ({ uint64_t v; __asm__ volatile("csrr %0, " #n : "=r"(v)); v; })
#define csr_write(n, v) __asm__ volatile("csrw " #n ", %0" :: "r"((uint64_t)(v)))
#define csr_set(n, v) __asm__ volatile("csrs " #n ", %0" :: "r"((uint64_t)(v)))

static uint64_t rdtime(void) { uint64_t t; __asm__ volatile("rdtime %0" : "=r"(t)); return t; }

void trap(struct trapframe *tf) {
    uint64_t cause = csr_read(scause);
    if ((int64_t)cause < 0 && (cause & 0xff) == 5) {          /* supervisor timer */
        ticks++;
        sbi_set_timer(rdtime() + TIMEBASE / 10);              /* 100 ms */
        return;
    }
    uint64_t epc = csr_read(sepc);
    kprintf("\n*** exception: scause=%x sepc=%x stval=%x\n", cause, epc, csr_read(stval));
    if (cause == 3) {                                         /* breakpoint: skip it */
        uint16_t insn = *(uint16_t *)epc;
        csr_write(sepc, epc + ((insn & 3) == 3 ? 4 : 2));
        return;
    }
    if (cause == 13 || cause == 15 || cause == 5 || cause == 7) {
        kprintf("    (bad access caught, skipping instruction)\n");
        uint16_t insn = *(uint16_t *)epc;
        csr_write(sepc, epc + ((insn & 3) == 3 ? 4 : 2));
        return;
    }
    kprintf("halting.\n");
    sbi_shutdown();
    (void)tf;
}

static int streq(const char *a, const char *b) { while (*a && *a == *b) a++, b++; return *a == *b; }

static void readline(char *buf, int n) {
    int i = 0;
    for (;;) {
        int c = sbi_getchar();
        if (c < 0) { __asm__ volatile("wfi"); continue; }
        if (c == '\r' || c == '\n') { putc('\n'); break; }
        if ((c == 0x7f || c == 8) && i > 0) { i--; puts("\b \b"); continue; }
        if (c >= ' ' && i < n - 1) { buf[i++] = c; putc(c); }
    }
    buf[i] = 0;
}

void kmain(uint64_t hartid, uint64_t dtb) {
    kprintf("\nmini-kernel booted on hart %d, DTB at %x\n", hartid, dtb);
    struct sbiret v = sbi_call(SBI_EXT_BASE, 0, 0, 0, 0);
    kprintf("SBI spec %d.%d\n", v.value >> 24, v.value & 0xffffff);

    csr_set(sie, 1 << 5);                    /* STIE */
    csr_set(sstatus, 1 << 1);                /* SIE */
    sbi_set_timer(rdtime() + TIMEBASE / 10);

    puts("commands: help ticks fault ebreak halt\n");
    char line[64];
    for (;;) {
        puts("> ");
        readline(line, sizeof line);
        if (streq(line, "help")) puts("help ticks fault ebreak halt\n");
        else if (streq(line, "ticks")) kprintf("%d timer interrupts (%d ms)\n", ticks, ticks * 100);
        else if (streq(line, "fault")) { volatile uint64_t *p = (uint64_t *)0x8; (void)*p; }
        else if (streq(line, "ebreak")) __asm__ volatile("ebreak");
        else if (streq(line, "halt")) { puts("bye\n"); sbi_shutdown(); }
        else if (line[0]) kprintf("unknown command: %s\n", line);
    }
}
