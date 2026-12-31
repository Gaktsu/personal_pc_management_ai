package com.aiagent.core.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import com.aiagent.core.model.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SourceValidityTest {

    private static final Instant NOW = Instant.parse("2026-12-30T10:00:00Z");

    @Test
    void 관찰을_마치지_못했거나_지문이_없으면_완전하지_않다() {
        assertThat(SourceValidity.isComplete(target(ScanStatus.SUCCESS, ProtectionStatus.GENERAL, "m", ChangeStatus.UNCHANGED)))
                .isTrue();
        assertThat(SourceValidity.isComplete(target(ScanStatus.FAILED, ProtectionStatus.GENERAL, "m", ChangeStatus.UNCHANGED)))
                .isFalse();
        assertThat(SourceValidity.isComplete(target(ScanStatus.SUCCESS, ProtectionStatus.GENERAL, null, ChangeStatus.UNCHANGED)))
                .isFalse();
        assertThat(SourceValidity.isComplete(target(ScanStatus.SUCCESS, ProtectionStatus.GENERAL, "m",
                ChangeStatus.DELETED_CONFIRMED))).isFalse();
        assertThat(SourceValidity.isComplete(target(ScanStatus.SUCCESS, ProtectionStatus.PROTECTED, null,
                ChangeStatus.UNCHANGED))).as("보호 대상은 지문이 없다").isTrue();
    }

    @ParameterizedTest
    @CsvSource({"m,d,c,true", "x,d,c,false", "m,x,c,false", "m,d,x,false", "m,,c,false"})
    void 세_지문이_모두_같아야_같은_관찰로_본다(String metadata, String direct, String coverage, boolean expected) {
        TargetObservation o = target(ScanStatus.SUCCESS, ProtectionStatus.GENERAL, "m", ChangeStatus.UNCHANGED);

        assertThat(SourceValidity.matches(o, metadata, direct, coverage)).isEqualTo(expected);
    }

    @Test
    void 전체_지문을_모르면_양쪽이_비어_있어도_같다고_보지_않는다() {
        TargetObservation o = target(ScanStatus.SUCCESS, ProtectionStatus.PROTECTED, null, ChangeStatus.UNCHANGED);

        assertThat(SourceValidity.matches(o, null, "d", "c")).isFalse();
    }

    @Test
    void 조회하지_못한_프로그램은_관찰한_것도_바뀐_것도_아니다() {
        ProgramMetadata before = new ProgramMetadata(1, "1", "C:\\A", InstallationStatus.INSTALLED, NOW, null);

        ProgramObservation unknown = program("2", InstallationStatus.UNKNOWN, null, ProgramChangeStatus.UNKNOWN);
        assertThat(SourceValidity.isObserved(unknown)).isFalse();
        assertThat(SourceValidity.isChanged(before, unknown)).isFalse();

        ProgramObservation removed = program("1", InstallationStatus.UNKNOWN, NOW, ProgramChangeStatus.REMOVAL_SUSPECTED);
        assertThat(SourceValidity.isObserved(removed)).isFalse();
        assertThat(SourceValidity.isChanged(before, removed)).isTrue();

        ProgramObservation same = program("1", InstallationStatus.INSTALLED, NOW, ProgramChangeStatus.UNCHANGED);
        assertThat(SourceValidity.isObserved(same)).isTrue();
        assertThat(SourceValidity.isChanged(before, same)).isFalse();
        assertThat(SourceValidity.isChanged(null, same)).as("처음 확인한 프로그램").isFalse();
        assertThat(SourceValidity.isChanged(before, program("2", InstallationStatus.INSTALLED, NOW,
                ProgramChangeStatus.UNCHANGED))).isTrue();
    }

    private static TargetObservation target(ScanStatus scan, ProtectionStatus protection, String hash, ChangeStatus change) {
        return new TargetObservation(1, 1, null, protection, NOW, CoverageStatus.COMPLETE, 0, "c", hash, 1L, "d", scan, change,
                0, false, "v");
    }

    private static ProgramObservation program(String version, InstallationStatus status, Instant collectedAt,
            ProgramChangeStatus change) {
        return new ProgramObservation(1, 1, version, "C:\\A", status, collectedAt, null, change);
    }
}
