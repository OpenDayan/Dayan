DAYAN := $(abspath ../..)
RTL := $(DAYAN)/generated/Rvtsoc-VerifRvtsocConfig
OUT ?= $(DAYAN)/out/bench
FIR := $(OUT)/Rvtsoc.fir
GRHSIM ?= grhsim
THREADS ?= 16
VOBJ := $(OUT)/verilator-$(THREADS)
GOBJ := $(OUT)/grhsim-$(THREADS)
FLAGS := -std=c++20 -O3 -march=native -pthread
GRHSIM_SCHED ?= -mllvm -pre-RA-sched=fast
export TMPDIR := $(OUT)/tmp

.PHONY: deps rtl firrtl vgen ggen vbuild gbuild vrun grun verilator grhsim
deps:
	mkdir -p $(TMPDIR)
	git -C "$(DAYAN)" submodule update --init
	git -C "$(DAYAN)/deps/rocket-chip" submodule update --init \
		dependencies/cde dependencies/diplomacy dependencies/hardfloat

rtl: deps
	$(MAKE) -C $(DAYAN) verilog VERILOG_TOP=Rvtsoc CONFIG=VerifRvtsocConfig MILL='./mill --no-server'

firrtl: deps
	cd $(DAYAN) && ./mill --no-server test.runMain dayan.rvtsoc.BenchFirrtl "$(OUT)"

verilator: rtl
	$(MAKE) vgen
	$(MAKE) vbuild
	$(MAKE) vrun

grhsim: firrtl
	$(MAKE) ggen
	$(MAKE) gbuild
	$(MAKE) grun

vgen: $(RTL)/filelist.f
	mkdir -p $(TMPDIR)
	verilator --cc --top-module Rvtsoc --threads $(THREADS) -I$(RTL) -f $< \
		--Mdir $(VOBJ) --timescale 1ns/1ps -Wno-fatal \
		--max-num-width 1048576 -O3 --x-assign fast --x-initial fast \
		--output-split 10000 --output-split-cfuncs 100 --compiler clang \
		-CFLAGS "$(FLAGS)" --exe $(CURDIR)/bench.cpp -o sim

ggen: $(FIR)
	mkdir -p $(TMPDIR)
	$(GRHSIM) --cc --threads $(THREADS) --top-module Rvtsoc --Mdir $(GOBJ) $(GRHSIM_FLAGS) $<

vbuild:
	$(MAKE) -C $(VOBJ) -f VRvtsoc.mk CXX=clang++ LINK=clang++

gbuild:
	$(MAKE) -C $(GOBJ) -f $(CURDIR)/wide.mk CXX=clang++ CXXFLAGS="$(FLAGS) -Wno-psabi" GRHSIM_SCHED="$(GRHSIM_SCHED)"
	clang++ $(FLAGS) -DGRHSIM -I$(GOBJ) bench.cpp $(GOBJ)/libgrhsim_Rvtsoc.a -o $(GOBJ)/sim

$(OUT)/mat.bin: mat.cpp workload.h $(addprefix $(DAYAN)/deps/dayan-base/device_tests/instr_enc/,tx_base_enc.h tx_mat_enc.h)
	mkdir -p $(TMPDIR)
	clang++ --target=riscv64-unknown-elf -fuse-ld=lld -march=rv64im_zicsr -mabi=lp64 -O2 -ffreestanding -nostdlib \
		-I$(DAYAN)/deps/dayan-base/device_tests/instr_enc -Wl,-Ttext=0x80000000,--oformat=binary $< -o $@

vrun: $(OUT)/mat.bin
	$(VOBJ)/sim $< $(PLUSARGS)

grun: $(OUT)/mat.bin
	$(GOBJ)/sim $< $(PLUSARGS)
