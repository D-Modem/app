# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Neo-Desktop
# libdmodem_jni.so: D-Modem's modem on a SIP line (libdmodem_sip, from the
# D-Modem submodule) with the app's engine and its JNI binding.
#
# D-Modem fetches libre and Mbed TLS while configuring and builds them
# with the NDK's toolchain for each ABI (cmake/libre.cmake there).
cmake_minimum_required(VERSION 3.22)
project(dmodem_android LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(DMODEM_SRC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../external/D-Modem
	CACHE PATH "the D-Modem tree")
if(NOT EXISTS ${DMODEM_SRC_DIR}/CMakeLists.txt)
	message(FATAL_ERROR "D-Modem not found in ${DMODEM_SRC_DIR}: "
		"git submodule update --init")
endif()
# dmodemd's sources: D-Modem's frontend/dmodemd (dmodemd/ in trees
# from before frontend/ and platforms/)
if(EXISTS ${DMODEM_SRC_DIR}/frontend/dmodemd/CMakeLists.txt)
	set(DMODEM_SRC_DMODEMD ${DMODEM_SRC_DIR}/frontend/dmodemd CACHE INTERNAL "")
else()
	set(DMODEM_SRC_DMODEMD ${DMODEM_SRC_DIR}/dmodemd CACHE INTERNAL "")
endif()

# only the modem on SIP: no tests, no PBX modules
set(DMODEM_DMODEMD ON CACHE BOOL "" FORCE)
set(DMODEM_TESTS OFF CACHE BOOL "" FORCE)
set(DMODEM_ASTERISK OFF CACHE BOOL "" FORCE)
set(DMODEM_FREESWITCH OFF CACHE BOOL "" FORCE)
set(DMODEM_ARI OFF CACHE BOOL "" FORCE)
add_subdirectory(${DMODEM_SRC_DIR} d-modem)
# (its u8 .. s64, include/dm_types.h: its headers take them, its own
# directories have the path, ours here and the host's tests' need it too)
set(DMODEM_SRC_INCLUDE ${DMODEM_SRC_DIR}/include CACHE INTERNAL "")
include_directories(${DMODEM_SRC_INCLUDE})

# the engine on its own (the host's tests build it too)
add_library(dmodem_engine STATIC engine.cpp peer_modem.cpp dmodem_engine.cpp)
target_include_directories(dmodem_engine PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(dmodem_engine PUBLIC dmodem_sip)
target_compile_options(dmodem_engine PRIVATE -Wall -Wextra)
set_target_properties(dmodem_engine PROPERTIES POSITION_INDEPENDENT_CODE ON)

if(ANDROID)
	# the USB modems (D-Modem's usb_line.cpp: a SmartUSB56, a
	# pico-serial Line stick, an Agere USB 2.0 soft modem, usb_agere.cpp,
	# Apple's USB Modem, usb_apple.cpp, a Cadmus2 soft modem,
	# usb_cadmus2.cpp, a pico-serial WB stick, usb_wb.cpp)
	# on the
	# device Android opened for the app:
	# libusb built here, and usb_line.cpp's three calls that look for the
	# device renamed to usb/usb_android.cpp's, which give it that one;
	# libusb_submit_transfer() renamed too, the transfers counted for the
	# log (usb/usb_transfers.cpp)
	include(usb/libusb.cmake)
	target_sources(dmodem_engine PRIVATE usb/usb_modem.cpp
		usb/usb_android.cpp usb/usb_transfers.cpp
		${DMODEM_SRC_DMODEMD}/usb_line.cpp
		${DMODEM_SRC_DMODEMD}/usb_agere.cpp
		${DMODEM_SRC_DMODEMD}/usb_apple.cpp
		${DMODEM_SRC_DMODEMD}/usb_cadmus2.cpp
		${DMODEM_SRC_DMODEMD}/usb_wb.cpp
		${DMODEM_SRC_DMODEMD}/si3056.cpp)
	set_source_files_properties(${DMODEM_SRC_DMODEMD}/usb_line.cpp
		PROPERTIES COMPILE_DEFINITIONS
		"libusb_init=dmodem_libusb_init;libusb_get_device_list=dmodem_libusb_get_device_list;libusb_open=dmodem_libusb_open;libusb_submit_transfer=dmodem_libusb_submit_transfer")
	# (a special build, -Pdmodem.special=led-probe: the Agere's GPIOs
	# flipped one by one at start, docs/agere-usb.md in D-Modem)
	set(agere_defs "libusb_submit_transfer=dmodem_libusb_submit_transfer")
	if(DMODEM_SPECIAL STREQUAL "led-probe")
		list(APPEND agere_defs DMODEM_AGERE_LED_PROBE)
	endif()
	set_source_files_properties(${DMODEM_SRC_DMODEMD}/usb_agere.cpp
		PROPERTIES COMPILE_DEFINITIONS "${agere_defs}")
	set_source_files_properties(${DMODEM_SRC_DMODEMD}/usb_apple.cpp
		${DMODEM_SRC_DMODEMD}/usb_cadmus2.cpp
		PROPERTIES COMPILE_DEFINITIONS
		"libusb_submit_transfer=dmodem_libusb_submit_transfer")
	target_compile_definitions(dmodem_engine PUBLIC DMODEM_ENGINE_USB)
	target_link_libraries(dmodem_engine PUBLIC dmodem_android_libusb)

	add_library(dmodem_jni SHARED jni.cpp)
	target_link_libraries(dmodem_jni PRIVATE dmodem_engine log)
	target_compile_options(dmodem_jni PRIVATE -Wall -Wextra)
	# 16 KB pages (Android 15 on)
	target_link_options(dmodem_jni PRIVATE
		-Wl,-z,max-page-size=16384 -Wl,--gc-sections)

	# the local shell's pseudo-terminals (plain C: the unit tests build it for the host too)
	add_library(dmodem_pty SHARED pty.c)
	target_compile_options(dmodem_pty PRIVATE -Wall -Wextra)
	target_link_options(dmodem_pty PRIVATE -Wl,-z,max-page-size=16384)

	# the SSH client (NativeSsh.kt): libdmodemssh on libssh and its own
	# Mbed TLS, libdmodem_ssh_jni.so (native-ssh, the GUI's and iOS's too)
	add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../../../native-ssh native-ssh)
endif()
