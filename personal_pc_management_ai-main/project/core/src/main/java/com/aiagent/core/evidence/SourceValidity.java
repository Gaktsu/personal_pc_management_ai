package com.aiagent.core.evidence;

import java.util.Objects;

import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.InstallationStatus;
import com.aiagent.core.model.ProgramChangeStatus;
import com.aiagent.core.model.ProgramMetadata;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.RegistrationStatus;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetMetadata;
import com.aiagent.core.model.TargetObservation;

/**
 * 근거의 출처를 이번 요청에서 확인했고 바뀌지 않았는지 판단하는 기준. 제출(mcp-server)과 확정(application)의 기준이 달라지면
 * 제출할 때 받은 근거를 확정할 때 버리게 되므로 두 단계가 이 기준을 함께 사용한다.
 */
public final class SourceValidity {

    private SourceValidity() {
    }

    /** 관찰값이 확정에 사용할 수 있을 만큼 완전한지 확인한다. 저장 장치와 하위 대상의 실패는 확인하지 않는다. */
    public static boolean isComplete(TargetObservation o) {
        // 조회하지 못한 보호 대상은 원래 지문이 없다. 그 외에는 지문이 없으면 변경 여부를 알 수 없다.
        return o.scanStatus() == ScanStatus.SUCCESS && o.changeStatus() != ChangeStatus.DELETED_CONFIRMED
                && o.collectedAt() != null
                && (o.metadataHash() != null || o.protectionStatus() == ProtectionStatus.PROTECTED);
    }

    /** 관찰한 저장 장치를 알고, 확정 대상이면 확정할 때와 같은 장치인지 확인한다. */
    public static boolean isSameVolume(Target target, TargetObservation o) {
        return o.volumeId() != null && (target.registrationStatus() != RegistrationStatus.CONFIRMED
                || o.volumeId().equals(target.volumeId()));
    }

    /** 직속 항목과 관찰 범위가 확정할 때와 같은지 확인한다. */
    public static boolean isSameNearby(TargetMetadata before, TargetObservation now) {
        return Objects.equals(before.directMetadataHash(), now.directMetadataHash())
                && Objects.equals(before.coverageHash(), now.coverageHash());
    }

    /** 전체 하위 항목이 확정할 때와 같은지 확인한다. */
    public static boolean isSameTree(TargetMetadata before, TargetObservation now) {
        return Objects.equals(before.metadataHash(), now.metadataHash()) && now.changeStatus() != ChangeStatus.CHANGED;
    }

    /** 관찰값의 지문이 저장된 지문과 같은지 확인한다. 전체 지문을 모르면 false이다. */
    public static boolean matches(TargetObservation o, String metadataHash, String directHash, String coverageHash) {
        return o.metadataHash() != null && o.metadataHash().equals(metadataHash)
                && Objects.equals(o.directMetadataHash(), directHash) && Objects.equals(o.coverageHash(), coverageHash);
    }

    /** 이번 요청에서 설치 여부를 확인한 프로그램인지 본다. 목록에 없거나 조회하지 못한 프로그램은 해당하지 않는다. */
    public static boolean isObserved(ProgramObservation o) {
        return o.installationStatus() != InstallationStatus.UNKNOWN && o.collectedAt() != null;
    }

    /**
     * 설치 정보가 바뀌었거나 제거되었을 수 있는지 확인한다. 조회하지 못한 프로그램은 바뀐 것으로 보지 않는다.
     *
     * @param before 확정 설치 정보. 없으면 null
     */
    public static boolean isChanged(ProgramMetadata before, ProgramObservation now) {
        return now.changeStatus() == ProgramChangeStatus.REMOVAL_SUSPECTED || isObserved(now) && before != null
                && (!Objects.equals(before.version(), now.version())
                        || !Objects.equals(before.installLocation(), now.installLocation())
                        || before.installationStatus() != now.installationStatus());
    }
}
