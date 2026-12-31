package com.aiagent.core.program;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class ProgramLocationsTest {

    private static final Path HOME = Path.of("C:\\Users\\gildong");
    private static final Path LOCAL = HOME.resolve("AppData\\Local");
    private static final Path PROGRAM_FILES = Path.of("C:\\Program Files");

    private final ProgramLocations locations = new ProgramLocations(Map.of(KnownLocation.PROGRAM_FILES, PROGRAM_FILES,
            KnownLocation.LOCAL_APP_DATA, LOCAL), HOME);

    @Test
    void 버전과_비트_표기를_뗀_이름과_제조사_폴더로_경로를_만든다() {
        assertThat(locations.namedPaths("Acme Editor 3.2 (x64)", null)).contains(LOCAL.resolve("Acme Editor"),
                LOCAL.resolve("AcmeEditor"), LOCAL.resolve("Acme\\Editor"), LOCAL.resolve("Programs\\Acme Editor"),
                PROGRAM_FILES.resolve("Acme Editor")).doesNotContain(LOCAL.resolve("Acme"));
        assertThat(locations.namedPaths("7-Zip 23.01 (x64)", null)).contains(PROGRAM_FILES.resolve("7-Zip"));
    }

    @Test
    void 설치_폴더_이름으로도_경로를_만든다() {
        assertThat(locations.namedPaths("편집기", PROGRAM_FILES.resolve("Acme\\Writer\\Application")))
                .contains(LOCAL.resolve("Acme\\Writer"), LOCAL.resolve("편집기"))
                .noneMatch(path -> path.endsWith("Application"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Microsoft", "Common Files", "Temp", "..", "1.0", "a/b", "CON", "C:"})
    void 뜻이_넓거나_경로로_쓸_수_없는_이름은_사용하지_않는다(String name) {
        assertThat(locations.namedPaths(name, null)).isEmpty();
    }

    @Test
    void 제안은_사전_정의_위치_아래의_상대_경로만_받는다() {
        assertThat(locations.resolve(KnownLocation.LOCAL_APP_DATA, "Acme/Editor\\Cache"))
                .isEqualTo(LOCAL.resolve("Acme\\Editor\\Cache"));
        assertThat(locations.resolve(KnownLocation.PROGRAM_DATA, "Acme")).as("이 PC에 없는 위치").isNull();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "..", "..\\Roaming", "Acme\\..\\..\\Roaming", "Acme\\.", "C:\\Windows", "C:Windows",
            "\\Windows", "\\\\server\\share", "//server/share", "\\\\?\\C:\\Windows", "Acme\\\\Editor", "Acme\\", "Acme*",
            "Acm?", "%TEMP%", "Acme:stream", "Acme.", "Acme ", "PROGRA~1", "nul", "Acme\\con.txt", "a\\b\\c\\d\\e",
            "Acme\u0000", "Acme\nEditor"})
    void 범위를_벗어날_수_있는_제안은_거부한다(String relativePath) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> locations.resolve(KnownLocation.LOCAL_APP_DATA, relativePath));
    }

    @ParameterizedTest
    @CsvSource({"C:\\,false", "C:\\Users,false", "C:\\Users\\gildong,false", "C:\\Users\\gildong\\Documents,false",
            "C:\\Users\\gildong\\AppData,false", "C:\\Users\\gildong\\AppData\\Local,false",
            "C:\\Users\\gildong\\AppData\\Local\\Programs,false", "C:\\Users\\other\\AppData\\Local\\Acme,false",
            "C:\\Program Files,false", "C:\\Program Files\\Acme,true", "D:\\Games\\Acme,true",
            "C:\\Users\\gildong\\AppData\\Local\\Acme,true"})
    void 너무_넓거나_다른_사용자의_위치는_허용하지_않는다(String path, boolean acceptable) {
        assertThat(locations.isAcceptable(Path.of(path))).isEqualTo(acceptable);
    }

    @Test
    void 여러_프로그램이_함께_쓰는_폴더는_전체를_허용하지_않는다() {
        for (String shared : List.of("Common Files", "common files", "Common Files\\Microsoft Shared", "Package Cache",
                "InstallShield Installation Information", "WindowsApps")) {
            assertThat(locations.isAcceptable(PROGRAM_FILES.resolve(shared))).as(shared).isFalse();
        }
        assertThat(locations.isAcceptable(LOCAL.resolve("Temp"))).isFalse();
        assertThat(locations.isAcceptable(PROGRAM_FILES.resolve("Common Files\\Acme"))).isTrue();
        assertThat(locations.isAcceptable(PROGRAM_FILES.resolve("Acme\\Common Files"))).isTrue();
    }

    @Test
    void 제조사_이름만_나오면_그_아래_폴더가_확인된_것으로_보지_않는다() {
        assertThat(ProgramLocations.isNamed(Path.of("Acme\\Browser"), List.of("Acme 제품"))).isFalse();
        assertThat(ProgramLocations.isNamed(Path.of("Acme\\Browser\\Cache"), List.of("Browser를 확인함"))).isTrue();
        assertThat(ProgramLocations.isNamed(Path.of("Common Files"), List.of("Common Files"))).isFalse();
        assertThat(ProgramLocations.isProgramMentioned("Acme Editor 3.2 (x64)", List.of("acme editor는 편집기다"))).isTrue();
        assertThat(ProgramLocations.isProgramMentioned("Acme Editor 3.2 (x64)", List.of("Acme는 회사다"))).isFalse();
    }

    @Test
    void 이름이_온전한_단어로_나올_때만_언급된_것으로_본다() {
        assertThat(ProgramLocations.isMentioned(Path.of("Acme\\Cache"), List.of("이름=ACME, 버전=1"))).isTrue();
        assertThat(ProgramLocations.isMentioned(Path.of("Acme"), List.of("Acmes", "MyAcme"))).isFalse();
        assertThat(ProgramLocations.isMentioned(Path.of("Acme"), List.of("설정은 Acme에 저장한다"))).isTrue();
        assertThat(ProgramLocations.isMentioned(Path.of("그림"), List.of("그림판"))).isFalse();
        assertThat(ProgramLocations.isMentioned(Path.of("Cache\\Temp"), List.of("Cache Temp"))).isFalse();
    }
}
