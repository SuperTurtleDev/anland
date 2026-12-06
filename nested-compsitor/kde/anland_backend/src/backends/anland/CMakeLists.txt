# anland-next KWin backend: one output, one root xdg_toplevel, awl-anw output.
if(PROJECT_VERSION VERSION_GREATER_EQUAL "6.4")
    target_compile_definitions(kwin PUBLIC ANLAND_KWIN_64=1)
endif()
if(PROJECT_VERSION VERSION_GREATER_EQUAL "6.6")
    target_compile_definitions(kwin PUBLIC ANLAND_KWIN_66=1)
endif()
if(PROJECT_VERSION VERSION_GREATER_EQUAL "6.7")
    target_compile_definitions(kwin PUBLIC ANLAND_KWIN_67=1)
endif()
if(PROJECT_VERSION VERSION_GREATER_EQUAL "6.8")
    target_compile_definitions(kwin PUBLIC ANLAND_KWIN_68=1)
endif()

find_program(WAYLAND_SCANNER wayland-scanner REQUIRED)
set(ANLAND_PROTO_DIR ${CMAKE_CURRENT_SOURCE_DIR}/protocols)
set(ANLAND_GEN_DIR ${CMAKE_CURRENT_BINARY_DIR}/anland-protocols)
file(MAKE_DIRECTORY ${ANLAND_GEN_DIR})

set(ANLAND_PROTO_SOURCES)
set(ANLAND_PROTO_HEADERS)
foreach(proto
    awl-anw-v1
    awl-dmabuf-v1
    awl-activity-protocol-v1
    awl-feature-protocol-v1
    awl-audio-v1
    awl-camera-v1)
    execute_process(
        COMMAND ${WAYLAND_SCANNER} client-header
                ${ANLAND_PROTO_DIR}/${proto}.xml
                ${ANLAND_GEN_DIR}/${proto}-client-protocol.h
        RESULT_VARIABLE ANLAND_SCANNER_RC)
    if(ANLAND_SCANNER_RC)
        message(FATAL_ERROR "wayland-scanner client-header failed for ${proto}")
    endif()
    execute_process(
        COMMAND ${WAYLAND_SCANNER} private-code
                ${ANLAND_PROTO_DIR}/${proto}.xml
                ${ANLAND_GEN_DIR}/${proto}-protocol.c
        RESULT_VARIABLE ANLAND_SCANNER_RC)
    if(ANLAND_SCANNER_RC)
        message(FATAL_ERROR "wayland-scanner private-code failed for ${proto}")
    endif()
    list(APPEND ANLAND_PROTO_SOURCES ${ANLAND_GEN_DIR}/${proto}-protocol.c)
    list(APPEND ANLAND_PROTO_HEADERS ${ANLAND_GEN_DIR}/${proto}-client-protocol.h)
endforeach()

# KWin's WaylandProtocols_xml already links wayland-text-input-unstable-v3-protocol.c
# into libkwin; only generate the client header to avoid duplicate interface symbols.
execute_process(
    COMMAND ${WAYLAND_SCANNER} client-header
            ${ANLAND_PROTO_DIR}/text-input-unstable-v3.xml
            ${ANLAND_GEN_DIR}/text-input-unstable-v3-client-protocol.h
    RESULT_VARIABLE ANLAND_SCANNER_RC)
if(ANLAND_SCANNER_RC)
    message(FATAL_ERROR "wayland-scanner client-header failed for text-input-unstable-v3")
endif()
list(APPEND ANLAND_PROTO_HEADERS ${ANLAND_GEN_DIR}/text-input-unstable-v3-client-protocol.h)

# The protocol files are produced at configure time; no GENERATED property is
# needed because they exist before target_sources is evaluated.

target_sources(kwin PRIVATE
    anland_audio.cpp
    anland_backend.cpp
    anland_camera.cpp
    anland_color.cpp
    anland_egl_backend.cpp
    anland_input.cpp
    anland_logging.cpp
    anland_output.cpp
    anland_text_input.cpp
    wayland/anland_wayland.cpp
    ${ANLAND_PROTO_SOURCES}
)
target_include_directories(kwin PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/wayland
    ${ANLAND_GEN_DIR}
)
target_link_libraries(kwin PRIVATE Libdrm::Libdrm PkgConfig::PipeWire Wayland::Client)
