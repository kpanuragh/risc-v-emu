#pragma once
#include <stdint.h>

struct sbiret { long error; long value; };

static inline struct sbiret sbi_call(long eid, long fid, long a0, long a1, long a2) {
    register long r0 __asm__("a0") = a0;
    register long r1 __asm__("a1") = a1;
    register long r2 __asm__("a2") = a2;
    register long r6 __asm__("a6") = fid;
    register long r7 __asm__("a7") = eid;
    __asm__ volatile("ecall" : "+r"(r0), "+r"(r1) : "r"(r2), "r"(r6), "r"(r7) : "memory");
    return (struct sbiret){r0, r1};
}

#define SBI_EXT_BASE 0x10
#define SBI_EXT_TIME 0x54494D45
#define SBI_EXT_SRST 0x53525354
#define SBI_EXT_DBCN 0x4442434E

static inline void sbi_putchar(char c) { sbi_call(SBI_EXT_DBCN, 2, (uint8_t)c, 0, 0); }

/* Returns -1 when no character is waiting (legacy console_getchar). */
static inline int sbi_getchar(void) { return (int)sbi_call(0x02, 0, 0, 0, 0).error; }

static inline void sbi_set_timer(uint64_t t) { sbi_call(SBI_EXT_TIME, 0, (long)t, 0, 0); }

static inline void sbi_shutdown(void) { sbi_call(SBI_EXT_SRST, 0, 0, 0, 0); }
