package com.aiagent.core.program;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import com.aiagent.core.model.ProgramSource;
import com.aiagent.core.model.ScanStatus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/** 실제 레지스트리를 읽기만 한다. PC마다 내용이 다르므로 프로그램 정보는 검증하거나 출력하지 않는다. */
@EnabledOnOs(OS.WINDOWS)
class WindowsUninstallRegistryTest {

    @Test
    void 실제_설치_목록을_모든_출처에서_읽는다() {
        InstalledProgramScan scan = new InstalledProgramScanner(new WindowsUninstallRegistry()).scan();

        assertThat(scan.sources()).containsOnlyKeys(ProgramSource.values());
        assertThat(scan.sources().get(ProgramSource.HKLM_64).status()).isNotEqualTo(ScanStatus.FAILED);
        assertThat(scan.sources().get(ProgramSource.HKLM_32).status()).isNotEqualTo(ScanStatus.FAILED);
        assertThat(scan.entries().isEmpty()).isFalse();
        assertThat(scan.entries().stream().allMatch(e -> e.name().indexOf('\0') < 0 && !e.name().isBlank())).isTrue();
    }

    @Test
    void 없는_항목은_실패_코드로_구분한다() {
        assertThatThrownBy(() -> new WindowsUninstallRegistry().read(ProgramSource.HKLM_64, "pc-cleanup-agent-no-such-key"))
                .isInstanceOfSatisfying(RegistryReadException.class,
                        e -> assertThat(e.code()).isEqualTo(RegistryReadException.NOT_FOUND));
    }

    @Test
    void 레지스트리_쓰기와_명령_실행_코드가_없다() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            List<Path> sources = files.filter(file -> file.toString().endsWith(".java")).toList();
            assertThat(sources).isNotEmpty();
            for (Path source : sources) {
                assertThat(Files.readString(source)).as(source.toString()).doesNotContainPattern(
                        "RegSetValue|RegCreateKey|RegDelete|registrySet|registryCreate|registryDelete|KEY_WRITE"
                                + "|KEY_ALL_ACCESS|ProcessBuilder|getRuntime\\(\\)\\.exec");
            }
        }
    }
}
