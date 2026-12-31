package com.aiagent.mcpserver.tool;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;

import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.EvidenceType;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TempEvidence;
import com.aiagent.core.repository.TempEvidenceRepository;

import org.springframework.stereotype.Component;

/** 도구가 조회한 사실을 임시 근거로 남긴다. 호출자가 연 쓰기 트랜잭션 안에서 사용한다. */
@Component
class EvidenceWriter {

    private final TempEvidenceRepository evidence;

    EvidenceWriter(TempEvidenceRepository evidence) {
        this.evidence = evidence;
    }

    /** 확정 근거와 임시 근거는 ID가 겹칠 수 있으므로 앞에 종류를 붙여 구분한다. */
    static String format(EvidenceRef ref) {
        return ref.tempEvidenceId() != null ? "T-" + ref.tempEvidenceId() : "C-" + ref.evidenceId();
    }

    /** 임시 근거 ID("T-1")를 해석한다. 형식이 다르거나 확정 근거이면 빈 값이다. */
    static Optional<Long> parseTemporary(String id) {
        return id != null && id.matches("T-\\d{1,18}") ? Optional.of(Long.parseLong(id.substring(2))) : Optional.empty();
    }

    /** 근거 ID("T-1", "C-1")를 해석한다. 형식이 다르면 빈 값이다. */
    static Optional<EvidenceRef> parse(String id) {
        if (id != null && id.matches("C-\\d{1,18}")) {
            return Optional.of(EvidenceRef.confirmed(Long.parseLong(id.substring(2))));
        }
        return parseTemporary(id).map(EvidenceRef::temporary);
    }

    String ofTarget(TargetObservation o, String tool, String content) {
        return save(new TempEvidence(null, o.requestId(), EvidenceType.METADATA, tool, content, null, hash(content),
                o.collectedAt() == null ? Instant.now() : o.collectedAt(), o.targetId(), null, null, o.metadataHash(),
                o.directMetadataHash(), o.coverageHash(), null));
    }

    String ofProgram(ProgramObservation o, String tool, String content) {
        return save(new TempEvidence(null, o.requestId(), EvidenceType.INSTALLED_PROGRAM, tool, content, o.programId(),
                hash(content), o.collectedAt(), null, null, null, null, null, null, null));
    }

    /**
     * 관련 경로를 확인한 근거. 경로와 프로그램 중 하나라도 바뀌면 유효하지 않도록 둘 다 출처로 남긴다.
     *
     * @param o 관련 경로의 관찰값
     */
    String ofRelatedPath(TargetObservation o, long programId, String tool, String content) {
        return save(new TempEvidence(null, o.requestId(), EvidenceType.RELATED_PATH, tool, content, programId,
                hash(content), o.collectedAt() == null ? Instant.now() : o.collectedAt(), o.targetId(), null, null,
                o.metadataHash(), o.directMetadataHash(), o.coverageHash(), null));
    }

    /** 제출한 관계를 다른 판단과 그룹의 근거로 사용할 수 있게 한다. 관계가 바뀌면 이 근거는 무효가 된다. */
    String ofRelationship(long requestId, long relationshipId, String tool, String content) {
        return save(new TempEvidence(null, requestId, EvidenceType.RELATIONSHIP, tool, content, null, hash(content),
                Instant.now(), null, null, relationshipId, null, null, null, null));
    }

    /** 외부 검색 결과. 이 PC의 대상이나 프로그램을 확인한 사실이 아니므로 출처 대상을 남기지 않는다. */
    String ofExternalSearch(long requestId, String url, String content) {
        return save(new TempEvidence(null, requestId, EvidenceType.EXTERNAL_SEARCH, url, content, null, hash(content),
                Instant.now(), null, null, null, null, null, null, null));
    }

    private String save(TempEvidence e) {
        return format(EvidenceRef.temporary(evidence.insertIfAbsent(e)));
    }

    static String hash(String content) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
