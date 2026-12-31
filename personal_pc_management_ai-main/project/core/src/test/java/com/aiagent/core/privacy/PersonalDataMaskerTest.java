package com.aiagent.core.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class PersonalDataMaskerTest {

    private final PersonalDataMasker masker = new PersonalDataMasker(List.of("gildong", "kim", "홍길동", "User", "DESKTOP-A1"));

    @Test
    void 프로필_폴더_이름을_가리고_나머지_구조는_유지한다() {
        assertThat(masker.path("C:\\Users\\Some One\\AppData\\Local\\Chrome\\User Data"))
                .isEqualTo("C:\\Users\\<USER>\\AppData\\Local\\Chrome\\User Data");
        assertThat(masker.path("D:\\backup\\users\\other\\x")).isEqualTo("D:\\backup\\users\\<USER>\\x");
        assertThat(masker.path("C:\\Users\\Public\\Documents")).isEqualTo("C:\\Users\\Public\\Documents");
        assertThat(masker.path("C:\\Users")).isEqualTo("C:\\Users");
        assertThat(masker.path("C:\\")).isEqualTo("C:\\");
        assertThat(masker.path(null)).isNull();
    }

    @Test
    void 이름만_요청해도_프로필_폴더이면_가린다() {
        assertThat(masker.nameOf("C:\\Users\\Some One")).isEqualTo("<USER>");
        assertThat(masker.nameOf("C:\\a\\cache")).isEqualTo("cache");
        assertThat(masker.nameOf("C:\\")).isEqualTo("C:\\");
    }

    @Test
    void 계정과_PC_이름은_어디에_있어도_가리되_짧은_이름은_단어일_때만_가린다() {
        assertThat(masker.path("D:\\GILDONG_backup\\kim-files\\kimchi\\홍길동의 문서\\desktop-a1.log"))
                .isEqualTo("D:\\<USER>_backup\\<USER>-files\\kimchi\\<USER>의 문서\\<USER>.log");
    }

    @Test
    void 이메일과_전화번호와_주민번호와_SID를_가린다() {
        assertThat(masker.path("D:\\a.b@example.com\\010-1234-5678\\900101-1234567\\S-1-5-21-1-2-3-1001"))
                .isEqualTo("D:\\<EMAIL>\\<PHONE>\\<ID_NUMBER>\\<SID>");
        assertThat(masker.path("C:\\app\\1.2.3-20261230")).isEqualTo("C:\\app\\1.2.3-20261230");
    }

    @Test
    void 문장에_섞인_프로필_경로를_가린다() {
        assertThat(masker.text("C:\\Users\\someone 폴더와 C:/Users/Some One/AppData, C:\\\\Users\\\\x\\\\y"))
                .isEqualTo("C:\\Users\\<USER> 폴더와 C:/Users/<USER>/AppData, C:\\\\Users\\\\<USER>\\\\y");
        assertThat(masker.text("C:\\Users\\Public\\a $1")).isEqualTo("C:\\Users\\Public\\a $1");
    }
}
