package com.aiagent.mcpserver.tool;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import com.aiagent.core.evidence.SourceValidity;
import com.aiagent.core.model.EvidenceRef;
import com.aiagent.core.model.LinkValidity;
import com.aiagent.core.model.Program;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.ProgramTarget;
import com.aiagent.core.model.RelationshipMember;
import com.aiagent.core.program.ProgramLocations;
import com.aiagent.core.repository.ConfirmedDataRepository;
import com.aiagent.core.repository.ObservationRepository;
import com.aiagent.core.repository.TargetRepository;
import com.aiagent.mcpserver.tool.SubmittedEvidence.Source;

import org.springframework.stereotype.Component;

/**
 * 대상을 프로그램의 그룹으로 묶을 근거가 있는지 검사한다. 대상 자체의 근거만으로는 어느 프로그램에 속하는지 알 수 없으므로,
 * 프로그램을 확인한 근거와 구성원마다 프로그램과 이어지는 연결을 모두 요구한다.
 */
@Component
class GroupEvidence {

    private final SubmittedEvidence evidence;
    private final ObservationRepository observations;
    private final ConfirmedDataRepository confirmed;
    private final TargetRepository targets;
    private final ProgramLocations locations;

    GroupEvidence(SubmittedEvidence evidence, ObservationRepository observations, ConfirmedDataRepository confirmed,
            TargetRepository targets, ProgramLocations locations) {
        this.evidence = evidence;
        this.observations = observations;
        this.confirmed = confirmed;
        this.targets = targets;
        this.locations = locations;
    }

    /**
     * 구성원은 다음 중 하나로 프로그램과 이어져야 한다: 설치 위치나 프로그램 이름으로 정해지는 경로의 안, 인용한 관련 경로 근거,
     * 프로그램이나 이어진 구성원이 있는 인용한 관계, 이전에 확정해 유효한 같은 그룹의 구성원.
     *
     * @param refs 유효성을 확인한 근거
     * @throws ToolException 프로그램을 이번 요청에서 확인하지 않았거나 연결할 근거가 부족한 경우
     */
    void require(long requestId, Program program, List<EvidenceRef> refs, Set<Long> memberIds) {
        ProgramObservation observed = observations.findProgram(requestId, program.id())
                .filter(SourceValidity::isObserved).orElseThrow(() -> new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE,
                        "이번 요청에서 설치 정보를 확인한 프로그램만 그룹으로 제출할 수 있습니다. get_installed_programs로 확인하세요."
                                + " 이전에 확정한 그룹은 제출하지 않아도 유지됩니다."));
        if (refs.stream().noneMatch(ref -> isAbout(requestId, program.id(), ref, new HashSet<>()))) {
            throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE,
                    "대상의 근거만으로는 프로그램에 속한다고 볼 수 없습니다. 이 프로그램을 확인한 근거를 함께 제출하세요.");
        }
        Set<Long> unlinked = new TreeSet<>(memberIds);
        unlinked.removeAll(linked(requestId, program, observed, refs, memberIds));
        if (!unlinked.isEmpty()) {
            throw new ToolException(ToolErrorCode.INSUFFICIENT_EVIDENCE, "이 프로그램과 이어지는 근거가 없는 구성원입니다: "
                    + unlinked.stream().limit(20).toList() + ". find_related_paths의 근거나, 프로그램의 근거로 제출한 관계를 인용하세요.");
        }
    }

    private Set<Long> linked(long requestId, Program program, ProgramObservation observed, List<EvidenceRef> refs,
            Set<Long> memberIds) {
        Path install = observed.installLocation() == null ? null : ProgramLocations.parse(observed.installLocation());
        Set<Path> roots = new HashSet<>(locations.namedPaths(program.name(), install));
        if (install != null && locations.isAcceptable(install)) {
            roots.add(install);
        }
        List<Source> sources = refs.stream().map(ref -> evidence.source(requestId, ref)).toList();
        sources.stream().filter(e -> Objects.equals(e.programId(), program.id()) && e.targetId() != null)
                .flatMap(e -> targets.findInRequest(requestId, e.targetId()).stream())
                .forEach(target -> roots.add(Path.of(target.absolutePath())));

        Set<Long> linked = confirmed.findGroupMembers(requestId, program.id()).stream()
                .filter(m -> m.validityStatus() == LinkValidity.VALID).map(ProgramTarget::targetId)
                .collect(Collectors.toCollection(HashSet::new));
        for (long id : memberIds) {
            Path path = Path.of(targets.findInRequest(requestId, id).orElseThrow().absolutePath());
            if (roots.stream().anyMatch(path::startsWith)) {
                linked.add(id);
            }
        }
        // 이어진 대상과 관계가 있는 대상도 이어진 것으로 본다. 새로 이어진 대상이 없을 때까지 반복한다.
        for (boolean grown = true; grown;) {
            grown = false;
            for (int i = 0; i < refs.size(); i++) {
                Set<Long> participants = evidence.members(requestId, sources.get(i)).stream()
                        .map(RelationshipMember::targetId).collect(Collectors.toSet());
                if (participants.stream().anyMatch(linked::contains)
                        || !participants.isEmpty() && isAbout(requestId, program.id(), refs.get(i), new HashSet<>())) {
                    grown |= linked.addAll(participants);
                }
            }
        }
        return linked;
    }

    /** 근거가 프로그램에서 나왔거나, 프로그램의 근거를 사용한 관계에서 나왔는지 확인한다. */
    private boolean isAbout(long requestId, long programId, EvidenceRef ref, Set<EvidenceRef> visited) {
        if (!visited.add(ref)) {
            return false;
        }
        Source e = evidence.source(requestId, ref);
        return Objects.equals(e.programId(), programId) || evidence.relationshipEvidence(requestId, e).stream()
                .anyMatch(used -> isAbout(requestId, programId, used, visited));
    }
}
