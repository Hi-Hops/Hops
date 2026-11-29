package com.hihops.hops.image.client.ocr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;

/** Windows에서는 시스템 설치보다 먼저 로드되는 구형 JDK 내장 C++ 런타임도 검사한다. */
final class NativeRuntimeRequirements {
    private static volatile boolean verified;

    private NativeRuntimeRequirements() {
    }

    static synchronized void verify() throws IOException {
        if (verified) return;
        if (System.getProperty("os.name").startsWith("Windows")) WindowsRuntime.verify();
        verified = true;
    }

    static void requireVersion(int major, int minor) throws IOException {
        if (major < 14 || (major == 14 && minor < 40)) {
            throw new IOException("Windows C++ 런타임 " + major + "." + minor
                    + "는 OCR에 사용할 수 없습니다. 최신 JDK 21과 Microsoft Visual C++ v14 Redistributable을 사용하세요.");
        }
    }

    private static final class WindowsRuntime {
        private static final KernelApi KERNEL = Native.load("kernel32", KernelApi.class);
        private static final VersionApi VERSION = Native.load("version", VersionApi.class);

        static void verify() throws IOException {
            Pointer loaded = KERNEL.GetModuleHandleW(new WString("msvcp140.dll"));
            String filename;
            if (loaded != null) {
                char[] name = new char[32_768];
                int length = KERNEL.GetModuleFileNameW(loaded, name, name.length);
                if (length <= 0 || length >= name.length) throw new IOException("Windows OCR 런타임을 확인할 수 없습니다");
                filename = new String(name, 0, length);
            } else {
                Path bundled = Path.of(System.getProperty("java.home"), "bin", "msvcp140.dll");
                filename = (Files.isRegularFile(bundled) ? bundled
                        : Path.of(System.getenv("SystemRoot"), "System32", "msvcp140.dll")).toString();
            }
            var path = new WString(filename);
            int size = VERSION.GetFileVersionInfoSizeW(path, new IntByReference());
            if (size <= 0 || size > 1024 * 1024) throw new IOException("Windows OCR 런타임이 필요합니다");
            try (var info = new Memory(size)) {
                var fixed = new PointerByReference();
                var length = new IntByReference();
                if (VERSION.GetFileVersionInfoW(path, 0, size, info) == 0
                        || VERSION.VerQueryValueW(info, new WString("\\"), fixed, length) == 0
                        || fixed.getValue() == null || length.getValue() < 16) {
                    throw new IOException("Windows OCR 런타임 버전을 확인할 수 없습니다");
                }
                int version = fixed.getValue().getInt(8);
                requireVersion(version >>> 16, version & 0xffff);
            }
        }
    }

    public interface KernelApi extends StdCallLibrary {
        Pointer GetModuleHandleW(WString name);
        int GetModuleFileNameW(Pointer module, char[] filename, int length);
    }

    public interface VersionApi extends StdCallLibrary {
        int GetFileVersionInfoSizeW(WString filename, IntByReference handle);
        int GetFileVersionInfoW(WString filename, int handle, int length, Pointer data);
        int VerQueryValueW(Pointer data, WString key, PointerByReference value, IntByReference length);
    }
}
