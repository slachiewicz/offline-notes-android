# tinyasr, a Rust library with no dependencies, built by cargo into a static library.
#
# Only its sources are fetched: the repository also holds about 1 GB of models.
# The crate on crates.io (0.1.0) is an older version under the GPL; the licence
# became Apache 2.0 on 2026-12-29, so do not pin a commit older than this one.
set(TINYASR_COMMIT c2e03f26442ab2e4b9e14c3919a85eede2f86d84)
set(TINYASR_SRC ${CMAKE_BINARY_DIR}/tinyasr-${TINYASR_COMMIT})

find_package(Git REQUIRED)
find_program(CARGO cargo HINTS $ENV{HOME}/.cargo/bin NO_CMAKE_FIND_ROOT_PATH)
if (NOT CARGO)
    message(FATAL_ERROR "cargo not found. Install Rust with rustup, then run: rustup target add aarch64-linux-android")
endif()

if (NOT EXISTS ${TINYASR_SRC}/.fetched)
    file(REMOVE_RECURSE ${TINYASR_SRC})
    file(MAKE_DIRECTORY ${TINYASR_SRC})
    foreach (args
            "init;-q"
            "remote;add;origin;https://github.com/dkaraush/tinyasr.git"
            "sparse-checkout;set;--no-cone;/src/;/include/;/Cargo.toml;/README.md;/LICENSE"
            "fetch;-q;--depth=1;--filter=blob:none;origin;${TINYASR_COMMIT}"
            "checkout;-q;FETCH_HEAD")
        execute_process(COMMAND ${GIT_EXECUTABLE} ${args} WORKING_DIRECTORY ${TINYASR_SRC} RESULT_VARIABLE rc)
        if (NOT rc EQUAL 0)
            message(FATAL_ERROR "Fetching tinyasr failed: git ${args}")
        endif()
    endforeach()
    file(TOUCH ${TINYASR_SRC}/.fetched)
endif()

set(TINYASR_TARGET aarch64-linux-android)
set(TINYASR_LIB ${CMAKE_BINARY_DIR}/tinyasr-cargo/${TINYASR_TARGET}/release/libtinyasr.a)
# A static library needs no Android linker. The kernels pick i8mm, dotprod or
# plain NEON at run time, so this does not depend on OFFLINENOTES_CPU_ARCH.
add_custom_command(
    OUTPUT ${TINYASR_LIB}
    COMMAND ${CARGO} build --release --lib --features c-api --target ${TINYASR_TARGET}
            --target-dir ${CMAKE_BINARY_DIR}/tinyasr-cargo
    WORKING_DIRECTORY ${TINYASR_SRC}
    COMMENT "Building tinyasr with cargo"
    VERBATIM)
add_custom_target(tinyasr_cargo DEPENDS ${TINYASR_LIB})

add_library(tinyasr STATIC IMPORTED GLOBAL)
set_target_properties(tinyasr PROPERTIES
    IMPORTED_LOCATION ${TINYASR_LIB}
    INTERFACE_INCLUDE_DIRECTORIES ${TINYASR_SRC}/include)
add_dependencies(tinyasr tinyasr_cargo)
