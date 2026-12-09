# Build with clang + lld (no GNU toolchain needed):
#   sudo apt install clang lld llvm
# Or with a GNU cross toolchain: make CC=riscv64-unknown-elf-gcc LD=riscv64-unknown-elf-ld
CC      ?= clang
LD      := ld.lld
OBJCOPY := llvm-objcopy
TARGET  := --target=riscv64-unknown-elf
CFLAGS  := $(TARGET) -march=rv64imac_zicsr -mabi=lp64 -mcmodel=medany -O2 -g \
           -ffreestanding -fno-builtin -nostdlib -Wall
ifeq ($(CC),cc)
  CC := clang
endif

all: hello.elf hello.bin

hello.elf: start.o main.o linker.ld
	$(LD) -T linker.ld -o $@ start.o main.o

%.o: %.c
	$(CC) $(CFLAGS) -c -o $@ $<

%.o: %.S
	$(CC) $(CFLAGS) -c -o $@ $<

hello.bin: hello.elf
	$(OBJCOPY) -O binary $< $@

run: hello.elf
	../../cli/build/install/rvemu/bin/rvemu $<

clean:
	rm -f *.o *.elf *.bin
