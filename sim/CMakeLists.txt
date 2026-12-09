cmake_minimum_required(VERSION 3.15)
project(npu_sim LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

find_package(verilator HINTS $ENV{VERILATOR_ROOT} ${VERILATOR_ROOT})
if(NOT verilator_FOUND)
    message(
        FATAL_ERROR
        "Verilator was not found. Either install it, or set the VERILATOR_ROOT environment variable"
    )
endif()

find_package(PkgConfig REQUIRED)
pkg_check_modules(ZSTD REQUIRED libzstd)

find_package(ZLIB REQUIRED)
find_package(Threads REQUIRED)
find_package(ftxui 7 CONFIG REQUIRED)

set(TOP_NAME "TestRvtsoc" CACHE STRING "Top module")
message(STATUS "TOP_NAME: ${TOP_NAME}")
set(CONFIG_NAME "VerifRvtsocConfig" CACHE STRING "Configuration name")
message(STATUS "CONFIG_NAME: ${CONFIG_NAME}")
configure_file(src/test_rvtsoc_config.h.in test_rvtsoc_config.h @ONLY)
set(RTL_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../generated/${TOP_NAME}-${CONFIG_NAME})
set(VERILOG_FILELIST ${RTL_DIR}/filelist.f)
set(INCLUDELIST ${RTL_DIR}/includelist.f)
# reconfigure when filelist.f changes
configure_file(
    ${VERILOG_FILELIST}
    "${CMAKE_CURRENT_BINARY_DIR}/filelist_${TOP_NAME}_copy.f"
    COPYONLY
)
configure_file(
    ${INCLUDELIST} 
    "${CMAKE_CURRENT_BINARY_DIR}/includelist_${TOP_NAME}_copy.f"
    COPYONLY
)
file(STRINGS ${INCLUDELIST} INCLUDELIST_STR)
# set(MANAGED_FILELIST "${CMAKE_CURRENT_BINARY_DIR}/filelist_${TOP_NAME}_managed.f")
# message(STATUS "Reading filelist from: ${VERILOG_FILELIST}")
# file(STRINGS ${VERILOG_FILELIST} FILELIST_SOURCES)
# list(TRANSFORM FILELIST_SOURCES PREPEND ${RTL_DIR}/)
# list(JOIN FILELIST_SOURCES "\n" FILELIST_STRING)
# file(WRITE ${MANAGED_FILELIST} "${FILELIST_STRING}\n")

set(V_SOURCES ${RTL_DIR}/${TOP_NAME}.sv)

set(C_SRC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/src)
file(GLOB_RECURSE C_SOURCES CONFIGURE_DEPENDS ${C_SRC_DIR}/*.cpp ${C_SRC_DIR}/*.h)
set(DAYAN_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../deps/dayan-base" CACHE PATH "Dayan-Base source tree")

# cpp
set(DRAMSIM3_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../deps/RVTNG/csrc/DRAMsim3)
add_subdirectory(${DRAMSIM3_DIR} ${CMAKE_CURRENT_BINARY_DIR}/CMakeFiles/dramsim3.dir EXCLUDE_FROM_ALL)

add_executable(${TOP_NAME} ${C_SOURCES})
set(DAYAN_DRIVER_DIR "${DAYAN_DIR}/host/driver")
file(GLOB DAYAN_HOST_SOURCES CONFIGURE_DEPENDS
    ${DAYAN_DRIVER_DIR}/hal/*.c
    ${DAYAN_DRIVER_DIR}/hal/backend/*/*.c
    ${DAYAN_DRIVER_DIR}/runtime/*.c
    ${DAYAN_DRIVER_DIR}/server/*.c)
list(REMOVE_ITEM DAYAN_HOST_SOURCES ${DAYAN_DRIVER_DIR}/server/main.c
    ${DAYAN_DRIVER_DIR}/hal/backend/inprocess/inprocess.c)
add_library(dayan_host STATIC ${DAYAN_HOST_SOURCES}
    ${DAYAN_DRIVER_DIR}/protocol.c src/dayan/service_output.c src/dayan/shared_backend.c)
set_target_properties(dayan_host PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON)
target_include_directories(dayan_host PUBLIC ${DAYAN_DIR}/host/include
    ${DAYAN_DRIVER_DIR}/hal ${DAYAN_DRIVER_DIR}/hal/include ${DAYAN_DRIVER_DIR}/server)
target_include_directories(dayan_host PRIVATE ${DAYAN_DRIVER_DIR} ${DAYAN_DRIVER_DIR}/runtime)
target_compile_options(dayan_host PRIVATE "-iquote${DAYAN_DIR}/device/include")
target_compile_definitions(dayan_host PRIVATE NPU_DAYAN_URAM_SIZE=0xc0000)
set_source_files_properties(${DAYAN_DRIVER_DIR}/protocol.c PROPERTIES
    COMPILE_DEFINITIONS "npu_ipc_listen=sim_dayan_unused_ipc_listen")
set_source_files_properties(${DAYAN_DRIVER_DIR}/server/server.c PROPERTIES
    COMPILE_DEFINITIONS "npu_service_open=sim_dayan_service_open;npu_service_rpc_kill_all_timeout=sim_dayan_shutdown_kill_all")
target_link_libraries(dayan_host PUBLIC Threads::Threads)
target_link_libraries(${TOP_NAME} PRIVATE dayan_host)

# Use a simulator-local build so the single-hart configuration does not
# overwrite firmware used by other Dayan-Base targets.
find_program(DAYAN_FIRMWARE_MAKE NAMES gmake make)
if(NOT DAYAN_FIRMWARE_MAKE)
    message(FATAL_ERROR "GNU Make is required to build Dayan-Base firmware")
endif()
set(DAYAN_FIRMWARE_DIR "${CMAKE_CURRENT_BINARY_DIR}/firmware")
set_source_files_properties(
    "${CMAKE_CURRENT_SOURCE_DIR}/../src/main/csrc/TestRvtsoc/main.cpp"
    PROPERTIES COMPILE_DEFINITIONS "NPU_DAYAN_FIRMWARE_DIR=\"${DAYAN_FIRMWARE_DIR}\"")
add_custom_target(dayan_firmware
    COMMAND "${DAYAN_FIRMWARE_MAKE}" -C "${DAYAN_DIR}/device"
        "BUILD=${DAYAN_FIRMWARE_DIR}" HARTS=1 URAM_SIZE=0x000c0000
        "${DAYAN_FIRMWARE_DIR}/npu-os.elf"
        "${DAYAN_FIRMWARE_DIR}/npu-os-api.elf"
    VERBATIM)
add_dependencies(${TOP_NAME} dayan_firmware)

target_include_directories(${TOP_NAME} PRIVATE
    ${INCLUDELIST_STR}
    ${RTL_DIR} ${C_SRC_DIR}
    ${CMAKE_CURRENT_BINARY_DIR}
    ${DRAMSIM3_DIR}/ext/headers
    ${ZSTD_INCLUDE_DIRS}
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/spdlog/include
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/dotenv-cpp/include
)
target_link_libraries(${TOP_NAME} PRIVATE dramsim3 ${ZSTD_LIBRARIES} ${ZLIB_LIBRARIES})
target_link_libraries(${TOP_NAME} PRIVATE ftxui::component ftxui::dom ftxui::screen)
# target_link_options(${TOP_NAME} PRIVATE -static)

# verilator
set(V_ARGS +define+DYPMUDPI -f ${VERILOG_FILELIST} --timescale 1ns/1ps -Wno-fatal --max-num-width 1048576 --timing -O3 --x-assign fast --x-initial fast --output-split 10000 --output-split-cfuncs 100 -CFLAGS -O3 -CFLAGS "-march=native"
-CFLAGS -DVL_USER_FATAL -CFLAGS -DVL_USER_STOP)

# threads for simulation
set(THREADS 1 CACHE STRING "Number of threads to use for simulation (0 to use all available cores)")
cmake_host_system_information(RESULT PHYSICAL_CORES QUERY NUMBER_OF_PHYSICAL_CORES)
cmake_host_system_information(RESULT LOGICAL_CORES QUERY NUMBER_OF_LOGICAL_CORES)
if (${THREADS} STREQUAL "0")
    set(THREADS ${PHYSICAL_CORES})
endif()
message(STATUS "THREADS: ${THREADS} (Physical cores: ${PHYSICAL_CORES}, Logical cores: ${LOGICAL_CORES})")

# TRACE_FST
option(TRACE_FST "Enable FST tracing" ON)
message(STATUS "FST: ${TRACE_FST}")

set(VERILATE_PREFIX V${TOP_NAME})
set(VDIR
    "${CMAKE_CURRENT_BINARY_DIR}/CMakeFiles/${TOP_NAME}.dir/${VERILATE_PREFIX}.dir"
)
set(VARGS_FILE "${VDIR}/verilator_args.txt")
# force re-generation
file(WRITE ${VARGS_FILE} "")

if (TRACE_FST)
    verilate(${TOP_NAME}
        SOURCES ${V_SOURCES}
        TOP_MODULE ${TOP_NAME}
        PREFIX ${VERILATE_PREFIX}
        TRACE_FST
        INCLUDE_DIRS ${RTL_DIR}
        THREADS ${THREADS}
        VERILATOR_ARGS ${V_ARGS}
    )
else()
    verilate(${TOP_NAME}
        SOURCES ${V_SOURCES}
        TOP_MODULE ${TOP_NAME}
        PREFIX ${VERILATE_PREFIX}
        INCLUDE_DIRS ${RTL_DIR}
        THREADS ${THREADS}
        VERILATOR_ARGS ${V_ARGS}
    )
endif()
