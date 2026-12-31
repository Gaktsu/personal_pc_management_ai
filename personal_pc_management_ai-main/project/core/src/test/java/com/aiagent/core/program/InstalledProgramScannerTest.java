package com.aiagent.core.program;

import static com.aiagent.core.model.ProgramSource.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.aiagent.core.model.ProgramRegistration;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.program.InstalledProgramScan.Entry;
import com.aiagent.core.program.InstalledProgramScan.SourceStatus;
import com.aiagent.core.testing.FakeUninstallRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class InstalledProgramScannerTest {

    private final FakeUninstallRegistry registry = new FakeUninstallRegistry();

    @Test
    void 모든_출처의_이름_버전_위치를_읽는다() {
        registry.install(HKLM_64, "{a}", "App64", "1.0", "C:\\App64");
        registry.install(HKLM_32, "b", "App32", "2.0", "C:\\App32");
        registry.install(HKCU, "c", "UserApp", "3.0", "C:\\UserApp");
        registry.install(HKCU_WOW64, "d", "UserApp32", "4.0", "C:\\UserApp32");

        InstalledProgramScan scan = scan();

        assertThat(scan.entries()).containsExactly(
                new Entry(new ProgramRegistration(HKLM_64, "{A}"), "App64", "1.0", "C:\\App64"),
                new Entry(new ProgramRegistration(HKLM_32, "B"), "App32", "2.0", "C:\\App32"),
                new Entry(new ProgramRegistration(HKCU, "C"), "UserApp", "3.0", "C:\\UserApp"),
                new Entry(new ProgramRegistration(HKCU_WOW64, "D"), "UserApp32", "4.0", "C:\\UserApp32"));
        assertThat(scan.sources().values()).containsOnly(new SourceStatus(ScanStatus.SUCCESS, null, 1));
    }

    @Test
    void 버전과_설치_위치가_없어도_추측하지_않고_프로그램을_기록한다() {
        registry.install(HKLM_64, "a", " App ", " ", null);

        assertThat(scan().entries()).containsExactly(new Entry(new ProgramRegistration(HKLM_64, "A"), "App", null, null));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', nullValues = "NULL", value = {
            "\"C:\\Program Files\\App\\\", C:\\Program Files\\App", "C:/App/, C:\\App", "D:\\, D:\\",
            "[INSTALLDIR], NULL", "App, NULL", "``, NULL"})
    void 설치_위치를_비교할_수_있는_형태로_정리한다(String stored, String expected) {
        registry.install(HKLM_64, "a", "App", "1", stored);

        assertThat(scan().entries().getFirst().installLocation()).isEqualTo(expected);
    }

    @Test
    void 이름이_없거나_다른_프로그램의_구성_요소인_항목은_프로그램으로_세지_않는다() {
        registry.install(HKLM_64, "nameless", null, "1", null);
        registry.put(HKLM_64, "update", new UninstallRegistry.Entry("Update", "1", null, "Office"));

        InstalledProgramScan scan = scan();

        assertThat(scan.entries()).isEmpty();
        assertThat(scan.sources()).containsEntry(HKLM_64, new SourceStatus(ScanStatus.SUCCESS, null, 0));
        assertThat(scan.isUnverifiable(new ProgramRegistration(HKLM_64, "nameless"))).isTrue();
    }

    @Test
    void 일부를_읽지_못해도_나머지를_읽고_출처별로_실패를_구분한다() {
        registry.fail(HKLM_64, "WIN32_5");
        registry.install(HKLM_32, "ok", "App", "1", null);
        registry.put(HKLM_32, "denied", null);

        InstalledProgramScan scan = scan();

        assertThat(scan.entries()).extracting(Entry::name).containsExactly("App");
        assertThat(scan.sources()).containsEntry(HKLM_64, new SourceStatus(ScanStatus.FAILED, "WIN32_5", 0))
                .containsEntry(HKLM_32, new SourceStatus(ScanStatus.PARTIAL_SUCCESS, "WIN32_5", 1))
                .containsEntry(HKCU, new SourceStatus(ScanStatus.SUCCESS, null, 0));
        assertThat(scan.isUnverifiable(new ProgramRegistration(HKLM_32, "denied"))).isTrue();
        assertThat(scan.isUnverifiable(new ProgramRegistration(HKLM_32, "gone"))).isFalse();
    }

    @Test
    void 목록_키가_없으면_사용자_목록은_비어_있는_것이고_시스템_목록은_실패이다() {
        registry.fail(HKCU, RegistryReadException.NOT_FOUND);
        registry.fail(HKLM_64, RegistryReadException.NOT_FOUND);

        InstalledProgramScan scan = scan();

        assertThat(scan.sources().get(HKCU).status()).isEqualTo(ScanStatus.SUCCESS);
        assertThat(scan.sources().get(HKLM_64).status()).isEqualTo(ScanStatus.FAILED);
    }

    private InstalledProgramScan scan() {
        return new InstalledProgramScanner(registry).scan();
    }
}
