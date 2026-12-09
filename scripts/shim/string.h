/* Minimal freestanding string.h for building riscv-tests env/v with clang. */
#pragma once
#include <stddef.h>
void *memcpy(void *dst, const void *src, size_t n);
void *memset(void *dst, int c, size_t n);
size_t strlen(const char *s);
int strcmp(const char *a, const char *b);
char *strcpy(char *dst, const char *src);
int memcmp(const void *a, const void *b, size_t n);
