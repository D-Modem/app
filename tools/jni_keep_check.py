#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Neo-Desktop
#
#    jni_keep_check.py - the release build's R8 kept each NativeModem
#                        method that the native library finds by name
#
#    usage: tools/jni_keep_check.py [SEEDS]
#
#    Reads the names from app/src/main/cpp/jni.cpp (the natives that
#    RegisterNatives binds and the callbacks that JNI_OnLoad looks up)
#    and finds each one in R8's seeds file (SEEDS, default
#    app/build/outputs/mapping/release/seeds.txt: the members that the
#    keep rules kept).  A name that is not there makes JNI_OnLoad fail
#    on the device, so it prints each one and exits 1.

import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JNI = os.path.join(ROOT, "app", "src", "main", "cpp", "jni.cpp")
SEEDS = os.path.join(ROOT, "app", "build", "outputs", "mapping", "release", "seeds.txt")
CLASS = "org.dmodem.app.android.NativeModem"

# a row of methods[] or callbacks[]: { "nativeStop", ... or { &on_log, "onLog", ...
ROW = re.compile(r'\{\s*(?:&\w+,\s*)?"((?:native|on)[A-Z]\w*)"')


def jni_names(path):
    """The method names that jni.cpp binds or looks up by name.

    path: the jni.cpp file.
    Returns the names as a sorted list.
    """
    with open(path, encoding="utf-8") as f:
        return sorted(set(ROW.findall(f.read())))


def kept_names(path):
    """The NativeModem method names that R8 kept.

    path: R8's seeds.txt file.
    Returns the names as a set.
    """
    # a row is "class: return name(args)"; a row without "(" is a field or the class
    member = re.compile(r"^" + re.escape(CLASS) + r":\s+\S+\s+(\w+)\(")
    with open(path, encoding="utf-8") as f:
        return {m.group(1) for m in map(member.match, f) if m}


def main(argv):
    """Compare the two lists and tell which names R8 removed.

    argv: the command line; argv[1] is the seeds file, if given.
    Returns the exit status: 0 if R8 kept all names, 1 if not.
    """
    seeds = argv[1] if len(argv) > 1 else SEEDS
    names = jni_names(JNI)
    if not names:
        print(f"{JNI}: no JNI names found (the check is out of date)")
        return 1
    missing = [n for n in names if n not in kept_names(seeds)]
    for n in missing:
        print(f"{CLASS}.{n}: removed by R8 (add it to app/proguard-rules.pro)")
    if not missing:
        print(f"R8 kept all {len(names)} JNI methods of {CLASS}")
    return 1 if missing else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
