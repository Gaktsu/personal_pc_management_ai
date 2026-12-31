package com.aiagent.core.scan;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.aiagent.core.model.ProtectionStatus;

/**
 * Windows 시스템 보호 경로를 고정 규칙으로 판별한다. 경로 비교는 대소문자를 구분하지 않는다.
 *
 * <p>Program Files, ProgramData, AppData는 전체를 보호하지 않고 OS가 관리하는 하위 경로만 지정한다.
 * 보호 경로를 포함하는 상위 디렉토리와 판별할 수 없는 경로는 UNKNOWN으로 두어 정리 후보 결정을 보류하게 한다.
 */
final class SystemProtectionRules {

    /** 모든 드라이브의 최상위에서 OS가 사용하는 이름 */
    private static final Set<String> PROTECTED_TOP_NAMES = Set.of("system volume information", "pagefile.sys",
            "hiberfil.sys", "swapfile.sys", "dumpstack.log.tmp", "bootmgr", "bootnxt");

    /** 시스템 드라이브에서는 보호하고, 다른 드라이브에서는 사용자가 만든 폴더일 수도 있는 이름 */
    private static final Set<String> SYSTEM_DRIVE_TOP_NAMES = Set.of("windows", "recovery", "boot", "efi",
            "$winreagent");

    /** OS가 만들지만 운영에 필요한지 확실하지 않은 이름 */
    private static final Set<String> UNKNOWN_TOP_NAMES = Set.of("$recycle.bin", "windows.old", "$windows.~bt",
            "$windows.~ws", "config.msi", "perflogs");

    private static final List<String> PROTECTED_PATHS = List.of(
            "Program Files\\Windows Defender", "Program Files\\Windows Defender Advanced Threat Protection",
            "Program Files\\Windows NT", "Program Files (x86)\\Windows Defender", "Program Files (x86)\\Windows NT",
            "ProgramData\\Microsoft\\Windows", "ProgramData\\Microsoft\\Windows Defender",
            "ProgramData\\Microsoft\\Crypto");

    private static final List<String> UNKNOWN_PATHS = List.of("Program Files\\WindowsApps", "ProgramData\\Packages");

    /** 사용자별 AppData 아래에서 로그인·암호화 등 OS 기능이 사용하는 경로 */
    private static final List<Path> UNKNOWN_APP_DATA = List.of(Path.of("Local", "Microsoft", "Windows"),
            Path.of("Local", "Microsoft", "Credentials"), Path.of("Local", "Microsoft", "Vault"),
            Path.of("Roaming", "Microsoft", "Credentials"), Path.of("Roaming", "Microsoft", "Crypto"),
            Path.of("Roaming", "Microsoft", "Protect"), Path.of("Roaming", "Microsoft", "SystemCertificates"),
            Path.of("Roaming", "Microsoft", "Vault"));

    private static final Path USERS = Path.of("Users");
    private static final Path APP_DATA = Path.of("AppData");

    private final Path systemRoot;
    private final Path systemDrive;
    private final List<Path> protectedPaths;
    private final List<Path> unknownPaths;
    private final Map<Path, Boolean> uncertainDrives = new ConcurrentHashMap<>();

    /** @param systemRoot Windows 설치 경로 */
    SystemProtectionRules(Path systemRoot) {
        this.systemRoot = systemRoot;
        this.systemDrive = systemRoot.getRoot();
        this.protectedPaths = PROTECTED_PATHS.stream().map(systemDrive::resolve).toList();
        this.unknownPaths = UNKNOWN_PATHS.stream().map(systemDrive::resolve).toList();
    }

    ProtectionStatus classify(Path path) {
        if (isProtected(path)) {
            return ProtectionStatus.PROTECTED;
        }
        return isUnknown(path) ? ProtectionStatus.UNKNOWN : ProtectionStatus.GENERAL;
    }

    private boolean isProtected(Path path) {
        if (path.startsWith(systemRoot) || isUnderAny(path, protectedPaths)) {
            return true;
        }
        if (path.getNameCount() == 0) {
            return false;
        }
        String top = lower(path.getName(0));
        if (PROTECTED_TOP_NAMES.contains(top) || isOnSystemDrive(path) && SYSTEM_DRIVE_TOP_NAMES.contains(top)) {
            return true;
        }
        // 사용자 레지스트리 파일
        String name = lower(path.getFileName());
        return name.startsWith("ntuser.") || name.startsWith("usrclass.dat");
    }

    private boolean isUnknown(Path path) {
        int depth = path.getNameCount();
        if (depth == 0 || isUnderAny(path, unknownPaths)
                || systemRoot.startsWith(path) || protectedPaths.stream().anyMatch(p -> p.startsWith(path))) {
            return true;
        }
        String top = lower(path.getName(0));
        if (UNKNOWN_TOP_NAMES.contains(top) || SYSTEM_DRIVE_TOP_NAMES.contains(top)) {
            return true;
        }
        if (path.getName(0).equals(USERS)) {
            // Users와 사용자 프로필 자체는 레지스트리 파일을 포함한다.
            if (depth <= 2) {
                return true;
            }
            if (depth > 3 && path.getName(2).equals(APP_DATA)
                    && isUnderAny(path.subpath(3, depth), UNKNOWN_APP_DATA)) {
                return true;
            }
        }
        return !isOnSystemDrive(path) && uncertainDrives.computeIfAbsent(path.getRoot(), this::isUncertainDrive);
    }

    /**
     * 다른 이름으로 시스템 드라이브에 접근하는 경로인지 확인한다. SUBST 드라이브는 실제 경로로 해석되지 않으므로
     * 볼륨 일련번호로 구분한다. 네트워크 경로는 실제 위치를 알 수 없으므로 판별하지 않는다.
     */
    private boolean isUncertainDrive(Path root) {
        if (root.toString().startsWith("\\\\")) {
            return true;
        }
        try {
            return volumeSerialNumber(root).equals(volumeSerialNumber(systemDrive));
        } catch (IOException e) {
            return true;
        }
    }

    private static Object volumeSerialNumber(Path root) throws IOException {
        return Files.getFileStore(root).getAttribute("volume:vsn");
    }

    private boolean isOnSystemDrive(Path path) {
        return systemDrive.equals(path.getRoot());
    }

    private static boolean isUnderAny(Path path, List<Path> parents) {
        for (Path parent : parents) {
            if (path.startsWith(parent)) {
                return true;
            }
        }
        return false;
    }

    private static String lower(Path name) {
        return name.toString().toLowerCase(Locale.ROOT);
    }
}
