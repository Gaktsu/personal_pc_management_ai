package com.aiagent.mcpserver.tool;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.aiagent.core.model.AnalysisRequest;
import com.aiagent.core.model.EvidenceType;
import com.aiagent.core.model.EvidenceValidity;
import com.aiagent.core.model.Program;
import com.aiagent.core.model.ProgramMetadata;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.RequestScope;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TempEvidence;
import com.aiagent.core.privacy.PersonalDataMasker;
import com.aiagent.core.program.KnownLocation;
import com.aiagent.core.program.ProgramLocations;
import com.aiagent.core.repository.ConfirmedDataRepository;
import com.aiagent.core.repository.ObservationRepository;
import com.aiagent.core.repository.ProgramRepository;
import com.aiagent.core.repository.TempEvidenceRepository;
import com.aiagent.mcpserver.repository.SubmissionRejectedException;
import com.aiagent.mcpserver.repository.SubmissionRejectedException.Reason;
import com.aiagent.mcpserver.tool.ExpansionAssigner.Assignment;
import com.aiagent.mcpserver.tool.RelatedPathCollector.Collected;
import com.aiagent.mcpserver.tool.TargetAccess.Allowed;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 같은 프로그램의 데이터가 있는 다른 경로를 찾는 도구. 임의의 경로를 받지 않으며, 어떤 경로를 허용할지는 Java가 결정한다.
 */
@Component
class RelatedPathTool {

    private static final String NAME = "find_related_paths";
    private static final Duration TIME_LIMIT = Duration.ofSeconds(30);
    private static final int MAX_PROPOSALS = 5;
    private static final int MAX_EVIDENCE = 10;

    /**
     * 에이전트가 제안하는 추가 경로
     *
     * @param relativePath 위치 아래의 상대 경로. 예: Mozilla\Firefox
     * @param evidenceIds 이 경로가 프로그램과 관련 있다고 판단한 근거
     */
    public record PathProposal(KnownLocation location, String relativePath, List<String> evidenceIds) {
    }

    /** 경로를 관련 있다고 본 이유 */
    public enum Basis {
        /** 설치 목록에 등록된 설치 위치 */
        INSTALL_LOCATION,
        /** 사전 정의 위치에서 프로그램 이름이나 설치 폴더 이름과 같은 경로 */
        PROGRAM_NAME,
        /** 근거와 함께 제안한 경로 */
        PROPOSAL
    }

    /**
     * @param sizeIncomplete 용량을 모르거나 일부만 합산했으면 true
     * @param childrenOmitted 하위 디렉토리가 너무 많아 list_children에 나오지 않는 것이 있으면 true
     * @param outsideInitialScope 사용자가 지정한 범위 밖에서 승인된 경로이면 true
     * @param reused 이미 수집한 정보를 사용했으면 true
     * @param assignment 이 세션에서 판단을 제출할 수 있는지. CURRENT_BATCH가 아니면 제출할 수 없다
     */
    public record RelatedPath(long targetId, String name, String maskedPath, Long sizeBytes, boolean sizeIncomplete,
            boolean childrenOmitted, boolean outsideInitialScope, boolean reused, Basis basis, String evidenceId,
            Assignment assignment) {
    }

    /** 확인하지 못했거나 허용하지 않은 경로. 사전 정의 위치에 없는 경로는 포함하지 않는다 */
    public record UnavailablePath(String maskedPath, Basis basis, ToolError error) {
    }

    public record RelatedPathsResult(long targetId, long programId, List<RelatedPath> paths,
            List<UnavailablePath> unavailable) {
    }

    private record Candidate(Basis basis, List<String> evidenceIds) {
    }

    private final ToolGuard guard;
    private final TargetAccess access;
    private final RelatedPathCollector collector;
    private final ExpansionAssigner assigner;
    private final ProgramLocations locations;
    private final ProgramRepository programs;
    private final ObservationRepository observations;
    private final ConfirmedDataRepository confirmed;
    private final TempEvidenceRepository tempEvidence;
    private final EvidenceWriter evidence;
    private final PersonalDataMasker masker;

    RelatedPathTool(ToolGuard guard, TargetAccess access, RelatedPathCollector collector, ExpansionAssigner assigner,
            ProgramLocations locations, ProgramRepository programs, ObservationRepository observations, ConfirmedDataRepository confirmed,
            TempEvidenceRepository tempEvidence, EvidenceWriter evidence, PersonalDataMasker masker) {
        this.guard = guard;
        this.access = access;
        this.collector = collector;
        this.assigner = assigner;
        this.locations = locations;
        this.programs = programs;
        this.observations = observations;
        this.confirmed = confirmed;
        this.tempEvidence = tempEvidence;
        this.evidence = evidence;
        this.masker = masker;
    }

    @Tool(name = NAME, description = """
            조사 중인 대상과 같은 프로그램의 데이터가 있는 디렉토리를 찾는다. 설치 위치와, Program Files·ProgramData·AppData에서
            프로그램 이름과 같은 경로를 먼저 확인한다. programId는 get_installed_programs로 먼저 조회해야 한다.
            다른 이름의 경로는 proposals로 제안할 수 있으며, 이 대상이나 프로그램을 조회한 근거(T-)가 그 폴더의 이름을 뒷받침할 때만
            조사한다. 외부 검색 결과는 보조로만 인용할 수 있고, 외부 검색 결과에만 나오는 이름의 경로는 조사하지 않는다.
            허용 여부는 고정 정책으로 결정하며 절대 경로는 받지 않는다. 경로를 찾지 못한 것이 관련 데이터가 없다는 뜻은 아니고,
            이름이 같다는 이유만으로 같은 프로그램의 데이터라고 확정하지 않는다. 반환된 경로의 하위는 list_children으로 조회한다.
            새로 찾은 경로를 이 세션에서 분석할지는 서버가 정한다. assignment가 CURRENT_BATCH인 대상만 판단을 제출한다.""")
    public ToolResponse<RelatedPathsResult> findRelatedPaths(
            @ToolParam(description = "조사 중인 대상 ID") Long targetId,
            @ToolParam(description = "프로그램 ID") Long programId,
            @ToolParam(required = false, description = "추가로 확인할 경로(최대 5개). location은 사전 정의 위치, relativePath는 그 아래의 "
                    + "상대 경로(예: Mozilla\\Firefox), evidenceIds는 근거 ID 목록") List<PathProposal> proposals) {
        return guard.run(NAME, TIME_LIMIT, Collections.singletonList(targetId),
                call -> relatedPaths(call, targetId, programId, proposals == null ? List.of() : proposals));
    }

    private ToolResponse<RelatedPathsResult> relatedPaths(ToolCall call, Long targetId, Long programId,
            List<PathProposal> proposals) {
        if (targetId == null || programId == null || proposals.size() > MAX_PROPOSALS
                || proposals.stream().anyMatch(Objects::isNull)) {
            throw new ToolException(ToolErrorCode.INVALID_INPUT,
                    "대상 ID와 프로그램 ID가 필요하며 경로 제안은 " + MAX_PROPOSALS + "개 이하여야 합니다.");
        }
        AnalysisRequest request = call.request();
        call.requireBudget(targetId);
        Allowed target = access.require(request, targetId);
        access.requireUnchanged(target);
        Program program = programs.findVisible(request.id(), programId).orElseThrow(() -> new ToolException(
                ToolErrorCode.NOT_ALLOWED, "이번 요청에서 사용할 수 없는 프로그램입니다."));
        ProgramObservation installed = observations.findProgram(request.id(), programId).orElseThrow(
                () -> new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE,
                        "이번 요청에서 확인하지 않은 프로그램입니다. get_installed_programs로 먼저 조회하세요."));

        Path installLocation = installLocation(installed);
        List<Path> named = locations.namedPaths(program.name(), installLocation);
        requireRelated(request, target.target(), program, installLocation, named);

        Map<Path, Candidate> candidates = new LinkedHashMap<>();
        if (installLocation != null) {
            candidates.put(installLocation, new Candidate(Basis.INSTALL_LOCATION, List.of()));
        }
        named.forEach(path -> candidates.putIfAbsent(path, new Candidate(Basis.PROGRAM_NAME, List.of())));
        List<UnavailablePath> unavailable = new ArrayList<>();
        // 형식이나 근거가 잘못된 제안이 하나라도 있으면 아무것도 조사하지 않고 입력을 고치게 한다.
        for (PathProposal proposal : proposals) {
            Path path = resolve(proposal);
            requireSupported(request, target.target(), program, named, path, proposal);
            if (path == null) {
                unavailable.add(new UnavailablePath(null, Basis.PROPOSAL,
                        ToolError.of(ToolErrorCode.NOT_FOUND, "이 PC에서 확인할 수 없는 위치입니다.")));
            } else {
                candidates.putIfAbsent(path, new Candidate(Basis.PROPOSAL, List.copyOf(proposal.evidenceIds())));
            }
        }

        List<RelatedPath> paths = new ArrayList<>();
        candidates.forEach((path, candidate) -> {
            try {
                paths.add(collector.collect(call, path,
                        collected -> describe(call, target.target(), program, candidate, collected)));
            } catch (ToolException e) {
                // 이름으로 만든 경로는 대부분 없는 것이 정상이므로 알리지 않는다.
                if (e.toError().code() != ToolErrorCode.NOT_FOUND || candidate.basis() != Basis.PROGRAM_NAME) {
                    unavailable.add(new UnavailablePath(masker.path(path.toString()), candidate.basis(), e.toError()));
                }
            } catch (SubmissionRejectedException e) {
                if (e.reason() != Reason.BUDGET_EXCEEDED) {
                    throw e;
                }
                unavailable.add(new UnavailablePath(masker.path(path.toString()), candidate.basis(), ToolError.of(
                        ToolErrorCode.BUDGET_EXCEEDED, "이번 요청에서 범위를 확장할 수 있는 횟수를 모두 사용했습니다.")));
            }
        });

        RelatedPathsResult result = new RelatedPathsResult(targetId, programId, paths, unavailable);
        if (paths.isEmpty() && !unavailable.isEmpty()) {
            return ToolResponse.failed(result,
                    ToolError.of(ToolErrorCode.ALL_FAILED, "조회한 경로가 없습니다. 경로별 오류를 확인하세요."));
        }
        return unavailable.isEmpty() && paths.stream().noneMatch(p -> p.sizeIncomplete() || p.childrenOmitted())
                ? ToolResponse.success(result) : ToolResponse.partial(result);
    }

    /** 이번에 확인한 설치 위치를 사용하고, 제거가 의심되어 위치를 모르면 이전에 확정한 위치를 사용한다. */
    private Path installLocation(ProgramObservation installed) {
        return Optional.ofNullable(installed.installLocation())
                .or(() -> confirmed.findProgramMetadata(installed.programId()).map(ProgramMetadata::installLocation))
                .map(ProgramLocations::parse).orElse(null);
    }

    /** 관련 없는 대상을 내세워 다른 프로그램의 경로로 범위를 넓히지 못하게 한다. */
    private void requireRelated(AnalysisRequest request, Target target, Program program, Path installLocation,
            List<Path> named) {
        Path path = Path.of(target.absolutePath());
        boolean related = installLocation != null && locations.isAcceptable(installLocation) && path.startsWith(installLocation)
                || named.stream().anyMatch(path::startsWith)
                || ProgramLocations.isMentioned(path, List.of(program.name()))
                || !tempEvidence.findRelatedPaths(request.id(), target.id(), program.id()).isEmpty();
        if (!related) {
            throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE, "이 대상이 해당 프로그램과 관련 있다는 근거가 없습니다.");
        }
    }

    private Path resolve(PathProposal proposal) {
        try {
            return locations.resolve(proposal.location(), proposal.relativePath());
        } catch (IllegalArgumentException e) {
            throw new ToolException(ToolErrorCode.INVALID_INPUT, e.getMessage());
        }
    }

    /**
     * 제안한 폴더가 이 프로그램의 것이라는 근거를 확인한다. 근거는 이번 요청에서 얻은 유효한 것이어야 한다.
     *
     * <p>이 PC에서 이 대상이나 프로그램을 조회한 근거가 폴더의 이름을 뒷받침해야 한다. 외부 검색 결과에 두 이름이 함께 나오는 것은
     * 연관의 증거가 아니므로 외부 근거만으로 나온 이름은 승인하지 않는다. 외부 근거는 프로그램과 폴더를 모두 언급할 때만 함께
     * 인용할 수 있다.
     *
     * @param named 프로그램 이름과 설치 위치로 정해지는 경로
     * @param path 제안한 실제 경로. 이 PC에 없는 위치이면 null
     */
    private void requireSupported(AnalysisRequest request, Target target, Program program, List<Path> named, Path path,
            PathProposal proposal) {
        List<String> ids = proposal.evidenceIds();
        if (ids == null || ids.isEmpty() || ids.size() > MAX_EVIDENCE) {
            throw new ToolException(ToolErrorCode.INVALID_INPUT, "제안마다 근거 ID가 1개 이상 " + MAX_EVIDENCE + "개 이하로 필요합니다.");
        }
        Path relative = Path.of(proposal.relativePath().replace('/', '\\'));
        List<String> collected = new ArrayList<>();
        for (String id : ids) {
            TempEvidence e = EvidenceWriter.parseTemporary(id).flatMap(value -> tempEvidence.find(request.id(), value))
                    .filter(found -> found.validityStatus() == EvidenceValidity.VALID)
                    .orElseThrow(() -> new ToolException(ToolErrorCode.NOT_ALLOWED, "이번 요청에서 사용할 수 없는 근거 ID입니다."));
            boolean ofProgram = Objects.equals(e.sourceProgramId(), program.id());
            boolean ofTarget = Objects.equals(e.sourceTargetId(), target.id());
            if (e.type() == EvidenceType.EXTERNAL_SEARCH) {
                List<String> external = List.of(e.content());
                if (!ProgramLocations.isProgramMentioned(program.name(), external)
                        || !ProgramLocations.isNamed(relative, external)) {
                    throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE,
                            "인용한 외부 검색 결과에서 이 프로그램과 제안한 경로를 함께 확인할 수 없습니다.");
                }
                continue;
            }
            if (!ofProgram && !ofTarget) {
                throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE, "이 대상이나 프로그램에 대한 근거가 아닙니다.");
            }
            if (e.type() != EvidenceType.RELATED_PATH) {
                // 관련 경로 근거의 내용에는 대상과 연결했던 다른 프로그램의 이름이 있을 수 있으므로 이름의 근거로 쓰지 않는다.
                collected.add(e.content());
            }
            if (ofProgram) {
                collected.add(program.name());
            }
            if (ofTarget) {
                collected.add(target.name());
            }
        }
        boolean underNamed = path != null && named.stream().anyMatch(path::startsWith);
        if (collected.isEmpty() || !underNamed && !ProgramLocations.isNamed(relative, collected)) {
            throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE,
                    "이 PC에서 조회한 근거로 제안한 경로와 프로그램의 연관을 확인할 수 없습니다. 외부 검색 결과만으로는 조사하지 않습니다.");
        }
    }

    /** 근거를 남기고 배정한다. 수집한 정보를 기록하는 트랜잭션 안에서 호출한다. */
    private RelatedPath describe(ToolCall call, Target target, Program program, Candidate candidate, Collected collected) {
        Allowed allowed = collected.allowed();
        TargetObservation o = allowed.observation();
        String path = allowed.target().absolutePath();
        // 근거에는 경로를 넣지 않는다. 대상은 출처 ID로 구분한다.
        String content = "조사 대상=" + target.id() + ", 프로그램=" + masker.text(program.name()) + ", 확인한 연관="
                + candidate.basis() + (candidate.evidenceIds().isEmpty() ? "" : ", 인용한 근거=" + candidate.evidenceIds());
        String evidenceId = o == null ? null : evidence.ofRelatedPath(o, program.id(), NAME, content);
        Assignment assignment = assigner.assign(call, allowed);
        return new RelatedPath(allowed.target().id(), masker.nameOf(path), masker.path(path), o == null ? null : o.sizeBytes(),
                o == null || !o.isSizeComplete(), collected.omittedChildren(),
                allowed.scope().scopeType() == RequestScope.APPROVED_EXPANSION, collected.reused(), candidate.basis(),
                evidenceId, assignment);
    }
}
