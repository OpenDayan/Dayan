include Makefile

grhsim-bounded-build: MAKE := $(MAKE) -f $(abspath $(firstword $(MAKEFILE_LIST)))

wide_sources := $(shell grep -lF '_BitInt(16384)' grhsim_Rvtsoc_tu*.cpp)
ifneq ($(wide_sources),)
$(wide_sources:.cpp=.o): private override CXXFLAGS += $(GRHSIM_SCHED)
endif
