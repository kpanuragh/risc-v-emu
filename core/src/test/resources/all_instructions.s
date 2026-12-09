.text
.globl _start
_start:
loc0:
  add a0, a1, a2
  sub t0, t1, t2
  sll s0, s1, a3
  slt a4, a5, a6
  sltu a7, s2, s3
  xor s4, s5, s6
  srl s7, s8, s9
  sra s10, s11, t3
  or t4, t5, t6
  and x1, x2, x3
  addw a0, a0, a1
  subw a0, a0, a1
  sllw a0, a0, a1
  srlw a0, a0, a1
  sraw a0, a0, a1
  mul a0, a1, a2
  mulh a0, a1, a2
  mulhsu a0, a1, a2
  mulhu a0, a1, a2
  div a0, a1, a2
  divu a0, a1, a2
  rem a0, a1, a2
  remu a0, a1, a2
  mulw a0, a1, a2
  divw a0, a1, a2
  divuw a0, a1, a2
  remw a0, a1, a2
  remuw a0, a1, a2
  addi a0, a1, -2048
  addi a0, a1, 2047
  slti a0, a1, -1
  sltiu a0, a1, 100
  xori a0, a1, 0x7ff
  ori a0, a1, 0x123
  andi a0, a1, -16
  addiw a0, a1, 5
  slli a0, a1, 63
  srli a0, a1, 33
  srai a0, a1, 1
  slliw a0, a1, 31
  srliw a0, a1, 3
  sraiw a0, a1, 7
  lb a0, -1(sp)
  lh a0, 2(sp)
  lw a0, 4(sp)
  ld a0, 8(sp)
  lbu a0, 0(a1)
  lhu a0, (a1)
  lwu a0, 2047(a1)
  sb a0, -2048(sp)
  sh a0, 2(sp)
  sw a0, 4(sp)
  sd a0, 8(sp)
  lui a0, 0x12345
  lui a0, 0xfffff
  auipc t0, 0x1
1:
  beq a0, a1, 1b
  bne a0, a1, 1b
  blt a0, a1, 2f
  bge a0, a1, 2f
  bltu a0, a1, 2f
  bgeu a0, a1, 2f
2:
  jal ra, 1b
  jal 2b
  jalr ra, 0(t0)
  jalr t1, -4(t0)
  ecall
  ebreak
  mret
  sret
  wfi
  sfence.vma
  sfence.vma a0, a1
  fence
  fence rw, rw
  fence.i
  csrrw a0, mstatus, a1
  csrrs a0, mie, a1
  csrrc a0, mip, a1
  csrrwi a0, mtvec, 5
  csrrsi a0, 0x340, 31
  csrrci a0, sstatus, 2
  lr.w a0, (a1)
  sc.w a0, a2, (a1)
  lr.d.aq a0, (a1)
  sc.d.rl a0, a2, (a1)
  amoswap.w a0, a2, (a1)
  amoadd.d.aqrl a0, a2, (a1)
  amoxor.w a0, a2, (a1)
  amoand.d a0, a2, (a1)
  amoor.w a0, a2, (a1)
  amomin.d a0, a2, (a1)
  amomax.w a0, a2, (a1)
  amominu.d a0, a2, (a1)
  amomaxu.w a0, a2, (a1)
  flw fa0, 4(sp)
  fld fa1, -8(sp)
  fsw fa0, 4(sp)
  fsd fa1, 8(sp)
  fadd.s fa0, fa1, fa2
  fsub.d fa0, fa1, fa2, rtz
  fmul.s ft0, ft1, ft2
  fdiv.d fs0, fs1, fs2
  fsqrt.s fa0, fa1
  fsqrt.d fa0, fa1, rup
  fsgnj.s fa0, fa1, fa2
  fsgnjn.d fa0, fa1, fa2
  fsgnjx.s fa0, fa1, fa2
  fmin.s fa0, fa1, fa2
  fmax.d fa0, fa1, fa2
  fcvt.s.d fa0, fa1
  fcvt.d.s fa0, fa1
  feq.s a0, fa1, fa2
  flt.d a0, fa1, fa2
  fle.s a0, fa1, fa2
  fclass.d a0, fa1
  fcvt.w.s a0, fa1, rtz
  fcvt.wu.d a0, fa1
  fcvt.l.s a0, fa1
  fcvt.lu.d a0, fa1, rmm
  fcvt.s.w fa0, a1
  fcvt.s.wu fa0, a1
  fcvt.s.l fa0, a1
  fcvt.d.lu fa0, a1
  fcvt.d.w fa0, a1
  fmv.x.w a0, fa1
  fmv.w.x fa0, a1
  fmv.x.d a0, fa1
  fmv.d.x fa0, a1
  fmadd.s fa0, fa1, fa2, fa3
  fmsub.d fa0, fa1, fa2, fa3, rne
  fnmsub.s fa0, fa1, fa2, fa3
  fnmadd.d fa0, fa1, fa2, fa3
  nop
  mv a0, a1
  not a0, a1
  neg a0, a1
  negw a0, a1
  sext.w a0, a1
  seqz a0, a1
  snez a0, a1
  sltz a0, a1
  sgtz a0, a1
  beqz a0, loc0
  bnez a0, loc0
  blez a0, loc0
  bgez a0, loc0
  bltz a0, loc0
  bgtz a0, loc0
  bgt a0, a1, loc0
  ble a0, a1, loc0
  bgtu a0, a1, loc0
  bleu a0, a1, loc0
  j loc0
  jr a0
  jalr a0
  ret
  csrr a0, mhartid
  csrw mscratch, a0
  csrs mstatus, a0
  csrc mstatus, a0
  csrwi mstatus, 8
  csrsi mie, 8
  csrci mie, 8
  rdcycle a0
  rdtime a0
  rdinstret a0
  fmv.s fa0, fa1
  fneg.d fa0, fa1
  fabs.s fa0, fa1
  frcsr a0
  fscsr a1
  fsrm a0, a1
  frflags a0
  unimp
  call far
  tail far
  la a0, msg
  lla a1, msg
  lw a2, msg
  sd a3, msg, t0
1: auipc a0, %pcrel_hi(msg)
  addi a0, a0, %pcrel_lo(1b)
  lui a0, %hi(msg)
  addi a0, a0, %lo(msg)
far:
  ret
.data
.balign 4096
msg: .asciz "hi\n"
.align 3
.dword 0x1122334455667788, msg
.word 1, -1
.half 0x1234
.byte 1, 2, 'a'
.zero 5
.float 1.5
.double -2.25
