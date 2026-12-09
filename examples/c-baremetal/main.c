/*
 * Bare-metal C on the emulator's QEMU-virt-like machine:
 * UART output, a tiny printf, reading CSRs and the CLINT timer.
 */
#include <stdarg.h>
#include <stdint.h>

#define UART_BASE 0x10000000UL
#define CLINT_MTIME 0x200BFF8UL

static volatile uint8_t *const uart = (volatile uint8_t *)UART_BASE;

static void putc(char c) {
    if (c == '\n') putc('\r');
    while (!(uart[5] & 0x20)) {}  /* LSR.THRE */
    uart[0] = c;
}

static void puts(const char *s) { while (*s) putc(*s++); }

static void print_num(uint64_t v, int base, int width, char pad) {
    char buf[24];
    int i = 0;
    do { buf[i++] = "0123456789abcdef"[v % base]; v /= base; } while (v);
    while (i < width) buf[i++] = pad;
    while (i) putc(buf[--i]);
}

/* Supports %d %u %x %p %s %c and a zero-padded width, e.g. %08x. */
static void printf(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    for (; *fmt; fmt++) {
        if (*fmt != '%') { putc(*fmt); continue; }
        char pad = ' ';
        int width = 0;
        fmt++;
        if (*fmt == '0') { pad = '0'; fmt++; }
        while (*fmt >= '0' && *fmt <= '9') width = width * 10 + (*fmt++ - '0');
        if (*fmt == 'l') fmt++;
        switch (*fmt) {
        case 'd': { int64_t v = va_arg(ap, int64_t); if (v < 0) { putc('-'); v = -v; } print_num(v, 10, width, pad); break; }
        case 'u': print_num(va_arg(ap, uint64_t), 10, width, pad); break;
        case 'x': print_num(va_arg(ap, uint64_t), 16, width, pad); break;
        case 'p': puts("0x"); print_num(va_arg(ap, uint64_t), 16, 16, '0'); break;
        case 's': puts(va_arg(ap, const char *)); break;
        case 'c': putc((char)va_arg(ap, int)); break;
        default: putc(*fmt);
        }
    }
    va_end(ap);
}

#define csr_read(name) ({ uint64_t v; __asm__ volatile("csrr %0, " #name : "=r"(v)); v; })

static uint64_t mtime(void) { return *(volatile uint64_t *)CLINT_MTIME; }

static void isa_string(uint64_t misa, char *out) {
    int n = 0;
    out[n++] = 'r'; out[n++] = 'v'; out[n++] = '6'; out[n++] = '4';
    for (int i = 0; i < 26; i++)
        if (misa & (1UL << i)) out[n++] = 'a' + i;
    out[n] = 0;
}

static uint64_t fib(int n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }

int main(void) {
    char isa[40];
    isa_string(csr_read(misa), isa);
    printf("Hello from bare-metal C!\n");
    printf("misa      = %s\n", isa);
    printf("mhartid   = %d\n", csr_read(mhartid));
    printf("mstatus   = %p\n", csr_read(mstatus));

    uint64_t t0 = mtime(), c0 = csr_read(instret);
    uint64_t f = fib(24);
    uint64_t t1 = mtime(), c1 = csr_read(instret);
    printf("fib(24)   = %u  (%u instructions, %u timer ticks)\n", f, c1 - c0, t1 - t0);
    return 0;
}
