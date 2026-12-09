# S-mode kernel for the emulator's built-in SBI (or OpenSBI fw_jump).
# In the app: Machine tab -> Boot mode "S-mode + SBI", then open kernel.elf.
# CLI: rvemu --sbi kernel.elf
CC      := clang
LD      := ld.lld
OBJCOPY := llvm-objcopy
CFLAGS  := --target=riscv64-unknown-elf -march=rv64imac_zicsr -mabi=lp64 -mcmodel=medany \
           -O2 -g -ffreestanding -fno-builtin -nostdlib -Wall

all: kernel.elf kernel.bin

kernel.elf: entry.o kernel.o linker.ld
	$(LD) -T linker.ld -o $@ entry.o kernel.o

%.o: %.c sbi.h
	$(CC) $(CFLAGS) -c -o $@ $<

%.o: %.S
	$(CC) $(CFLAGS) -c -o $@ $<

kernel.bin: kernel.elf
	$(OBJCOPY) -O binary $< $@

run: kernel.elf
	../../cli/build/install/rvemu/bin/rvemu --sbi $<

clean:
	rm -f *.o *.elf *.bin
