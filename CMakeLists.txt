cmake_minimum_required(VERSION 3.10)
project(anland C)

set(CMAKE_C_STANDARD 11)
include(CTest)
if(BUILD_TESTING AND NOT ANDROID)
    add_executable(anland_tablet_test libdisplay_producer/tests/tablet_test.c)
    target_include_directories(anland_tablet_test PRIVATE libdisplay_producer common)
    add_test(NAME native_tablet_protocol COMMAND anland_tablet_test)
    add_executable(anland_hdr_policy_test libdisplay_producer/tests/hdr_policy_test.c)
    target_include_directories(anland_hdr_policy_test PRIVATE libdisplay_producer)
    add_test(NAME hdr_consumer_policy COMMAND anland_hdr_policy_test)
    add_executable(anland_hdr_device_control_test libdisplay_producer/tests/hdr_device_control_test.c)
    target_include_directories(anland_hdr_device_control_test PRIVATE libdisplay_producer common)
    target_compile_options(anland_hdr_device_control_test PRIVATE -ffunction-sections -fdata-sections)
    set_property(TARGET anland_hdr_device_control_test APPEND_STRING PROPERTY LINK_FLAGS " -Wl,--gc-sections")
    add_test(NAME hdr_device_control COMMAND anland_hdr_device_control_test)
endif()
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -Wall -Wextra -Wpedantic")
add_library(socket_utils STATIC common/socket_utils.c)
set_target_properties(socket_utils PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_include_directories(socket_utils PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/common)

if(ANDROID)
    add_library(display_daemon_lib STATIC libdisplay_daemon/display_daemon.c)
    target_link_libraries(display_daemon_lib socket_utils)

    add_executable(display_daemon daemon/daemon.c)
    target_link_libraries(display_daemon display_daemon_lib socket_utils)

    add_library(display_consumer SHARED libdisplay_consumer/display_consumer.c)
    target_link_libraries(display_consumer socket_utils)
else()
    add_library(display_daemon_lib STATIC libdisplay_daemon/display_daemon.c)
    target_link_libraries(display_daemon_lib socket_utils pthread)

    add_executable(display_daemon daemon/daemon.c)
    target_link_libraries(display_daemon display_daemon_lib socket_utils pthread)

    add_subdirectory(libdisplay_producer)

    add_library(display_consumer SHARED libdisplay_consumer/display_consumer.c)
    target_link_libraries(display_consumer socket_utils pthread)

    if(BUILD_TESTING)
        add_executable(anland_render_wait_test libdisplay_consumer/tests/render_wait_test.c)
        target_include_directories(anland_render_wait_test PRIVATE libdisplay_consumer)
        target_link_libraries(anland_render_wait_test PRIVATE display_consumer socket_utils pthread)
        add_test(NAME consumer_render_wait COMMAND anland_render_wait_test)
        set_tests_properties(consumer_render_wait PROPERTIES TIMEOUT 15)

        # Both libraries expose some of the same C names. Give the consumer
        # symbols test-local names so both endpoints can run in one process.
        add_executable(anland_extended_display_test libdisplay_consumer/tests/extended_display_test.c
            libdisplay_consumer/display_consumer.c)
        target_include_directories(anland_extended_display_test PRIVATE libdisplay_consumer
            libdisplay_producer libdisplay_daemon)
        target_compile_definitions(anland_extended_display_test PRIVATE
            connect_to_deamon=consumer_connect_to_deamon disconnect=consumer_disconnect
            get_data_fd=consumer_get_data_fd get_audio_fd=consumer_get_audio_fd
            set_fallback_callback=consumer_set_fallback_callback)
        target_link_libraries(anland_extended_display_test PRIVATE display_producer display_daemon_lib socket_utils pthread)
        add_test(NAME extended_display_transport COMMAND anland_extended_display_test)
        set_tests_properties(extended_display_transport PROPERTIES TIMEOUT 15)
    endif()
endif()
