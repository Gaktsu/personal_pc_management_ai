package com.aiagent.core.program;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.aiagent.core.model.ProgramSource;

import com.sun.jna.Native;
import com.sun.jna.platform.win32.Advapi32;
import com.sun.jna.platform.win32.WinError;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinReg.HKEY;
import com.sun.jna.platform.win32.WinReg.HKEYByReference;
import com.sun.jna.platform.win32.WinReg;
import com.sun.jna.ptr.IntByReference;

import org.springframework.stereotype.Component;

/**
 * Windows API로 설치 목록을 읽는다. 모든 키를 읽기 권한(KEY_READ)으로만 열고, 경로는 아래 상수로 고정한다.
 * 외부 명령을 실행하지 않는다.
 */
@Component
class WindowsUninstallRegistry implements UninstallRegistry {

    private static final String UNINSTALL = "Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall";
    private static final String WOW64_UNINSTALL = "Software\\Wow6432Node\\Microsoft\\Windows\\CurrentVersion\\Uninstall";
    /** 레지스트리 키 이름의 최대 길이(255)와 끝의 NUL */
    private static final int MAX_KEY_NAME = 256;

    @Override
    public List<String> keyNames(ProgramSource source) throws RegistryReadException {
        return withKey(source, "", key -> {
            List<String> names = new ArrayList<>();
            while (true) {
                char[] name = new char[MAX_KEY_NAME];
                int code = Advapi32.INSTANCE.RegEnumKeyEx(key, names.size(), name, new IntByReference(MAX_KEY_NAME),
                        null, null, null, null);
                if (code == WinError.ERROR_NO_MORE_ITEMS) {
                    return names;
                }
                check(code);
                names.add(Native.toString(name));
            }
        });
    }

    @Override
    public Entry read(ProgramSource source, String keyName) throws RegistryReadException {
        return withKey(source, "\\" + keyName, key -> new Entry(text(key, "DisplayName"), text(key, "DisplayVersion"),
                text(key, "InstallLocation"), text(key, "ParentKeyName")));
    }

    private interface KeyReader<T> {
        T read(HKEY key) throws RegistryReadException;
    }

    private static <T> T withKey(ProgramSource source, String child, KeyReader<T> reader) throws RegistryReadException {
        HKEY root = switch (source) {
            case HKLM_64, HKLM_32 -> WinReg.HKEY_LOCAL_MACHINE;
            case HKCU, HKCU_WOW64 -> WinReg.HKEY_CURRENT_USER;
        };
        String path = source == ProgramSource.HKCU_WOW64 ? WOW64_UNINSTALL : UNINSTALL;
        int view = source == ProgramSource.HKLM_32 ? WinNT.KEY_WOW64_32KEY : WinNT.KEY_WOW64_64KEY;
        try {
            HKEYByReference opened = new HKEYByReference();
            check(Advapi32.INSTANCE.RegOpenKeyEx(root, path + child, 0, WinNT.KEY_READ | view, opened));
            try {
                return reader.read(opened.getValue());
            } finally {
                Advapi32.INSTANCE.RegCloseKey(opened.getValue());
            }
        } catch (LinkageError e) {
            // JNA의 네이티브 라이브러리를 불러오지 못한 환경에서도 분석은 계속하고 조회 실패로 기록한다.
            throw new RegistryReadException("NATIVE_UNAVAILABLE");
        }
    }

    /** 문자열 값을 읽는다. 환경 변수가 든 값은 Windows가 풀어서 돌려준다. 값이 없거나 문자열이 아니면 null이다. */
    private static String text(HKEY key, String valueName) throws RegistryReadException {
        IntByReference size = new IntByReference();
        int code = Advapi32.INSTANCE.RegGetValue(key, null, valueName, Advapi32.RRF_RT_REG_SZ, null, (byte[]) null, size);
        if (code == WinError.ERROR_FILE_NOT_FOUND || code == WinError.ERROR_UNSUPPORTED_TYPE) {
            return null;
        }
        check(code);
        byte[] data = new byte[size.getValue()];
        check(Advapi32.INSTANCE.RegGetValue(key, null, valueName, Advapi32.RRF_RT_REG_SZ, null, data, size));
        String value = new String(data, 0, size.getValue(), StandardCharsets.UTF_16LE);
        int end = value.indexOf('\0');
        return end < 0 ? value : value.substring(0, end);
    }

    private static void check(int code) throws RegistryReadException {
        if (code != WinError.ERROR_SUCCESS) {
            throw new RegistryReadException("WIN32_" + code);
        }
    }
}
