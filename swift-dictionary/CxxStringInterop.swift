//
//  CxxStringInterop.swift
//  Hoshi Reader
//
//  Copyright © 2026 Manhhao.
//  SPDX-License-Identifier: GPL-3.0-or-later
//
//  The C++ import graph can make the String(std.string) overlay unavailable
//  in a device build, even in this file. Decode the UTF-8 bytes explicitly.
//
import CxxStdlib

/// Use the byte count from the C++ string so embedded NULs survive conversion.
@inline(__always)
nonisolated func cxxStringToSwift(_ cxxString: std.string) -> String {
    withExtendedLifetime(cxxString) {
        let bytes = UnsafeRawBufferPointer(start: cxxString.__c_strUnsafe(), count: cxxString.size())
        return String(decoding: bytes, as: UTF8.self)
    }
}
