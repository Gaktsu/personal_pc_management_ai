package com.aiagent.core.program;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.aiagent.core.model.InstallationStatus;
import com.aiagent.core.model.KnownProgram;
import com.aiagent.core.model.ProgramChangeStatus;
import com.aiagent.core.model.ProgramObservation;
import com.aiagent.core.model.ProgramRegistration;
import com.aiagent.core.model.ProgramSourceResult;
import com.aiagent.core.program.InstalledProgramScan.Entry;
import com.aiagent.core.repository.ObservationRepository;
import com.aiagent.core.repository.ProgramRepository;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 설치 목록을 이전 확정 정보와 비교해 요청의 임시 저장소에 기록한다. 확정 데이터는 읽기만 한다. */
@Component
public class InstalledProgramRecorder {

    private final ProgramRepository programs;
    private final ObservationRepository observations;

    public InstalledProgramRecorder(ProgramRepository programs, ObservationRepository observations) {
        this.programs = programs;
        this.observations = observations;
    }

    /**
     * 조회 결과를 기록한다. 같은 요청에서 다시 호출하면 이전 관찰값을 대체하고, 이미 발급한 프로그램 ID를 유지한다.
     *
     * <p>호출자가 쓰기 잠금을 얻고 요청이 열려 있는지 확인한 트랜잭션 안에서 호출해야 한다.
     *
     * @param requestId 분석 요청 ID
     * @param scan 설치 목록 조회 결과
     * @return 변경 상태별 프로그램 ID
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<ProgramChangeStatus, List<Long>> record(long requestId, InstalledProgramScan scan) {
        scan.sources().forEach((source, result) -> observations.saveProgramSource(new ProgramSourceResult(requestId, source,
                result.status(), result.failureCode(), result.programCount(), scan.collectedAt())));

        List<KnownProgram> known = programs.findKnown(requestId);
        Map<KnownProgram, List<Entry>> matched = new LinkedHashMap<>();
        List<ProgramObservation> found = new ArrayList<>();
        for (List<Entry> duplicates : groupDuplicates(scan.entries())) {
            Map<KnownProgram, List<Entry>> owned = new LinkedHashMap<>();
            List<Entry> unowned = new ArrayList<>();
            for (Entry entry : duplicates) {
                // 이미 다른 값의 항목과 연결된 프로그램에는 더 연결하지 않는다. 값이 갈라진 항목은 별도의 프로그램으로 본다.
                known.stream().filter(k -> !matched.containsKey(k))
                        .filter(k -> ProgramRegistration.parse(k.registrations()).contains(entry.registration()))
                        .findFirst().ifPresentOrElse(k -> owned.computeIfAbsent(k, key -> new ArrayList<>()).add(entry),
                                () -> unowned.add(entry));
            }
            if (owned.isEmpty()) {
                Entry first = unowned.getFirst();
                long id = programs.insertProvisional(requestId, first.name());
                found.add(installed(requestId, id, first, registrations(unowned), scan,
                        ProgramChangeStatus.NEW_OBSERVATION));
            } else {
                owned.values().iterator().next().addAll(unowned);
                matched.putAll(owned);
            }
        }
        for (KnownProgram program : known) {
            List<Entry> entries = matched.get(program);
            if (entries != null) {
                found.add(compare(requestId, program, entries, scan));
            } else {
                found.add(missing(requestId, program, scan));
            }
        }

        Map<ProgramChangeStatus, List<Long>> changes = new EnumMap<>(ProgramChangeStatus.class);
        for (ProgramObservation observation : found) {
            observations.saveProgram(observation);
            changes.computeIfAbsent(observation.changeStatus(), key -> new ArrayList<>()).add(observation.programId());
        }
        return changes;
    }

    /** 키 이름, 이름, 버전, 위치가 모두 같은 항목만 중복으로 본다. 이름만 같으면 다른 프로그램일 수 있다. */
    private static Collection<List<Entry>> groupDuplicates(List<Entry> entries) {
        record Identity(String keyName, String name, String version, String installLocation) {
        }
        return entries.stream().collect(Collectors.groupingBy(e -> new Identity(e.registration().keyName(), e.name(),
                e.version(), e.installLocation()), LinkedHashMap::new, Collectors.toList())).values();
    }

    private static ProgramObservation compare(long requestId, KnownProgram before, List<Entry> entries,
            InstalledProgramScan scan) {
        Entry now = entries.getFirst();
        ProgramChangeStatus change;
        if (before.installationStatus() == null) {
            change = ProgramChangeStatus.NEW_OBSERVATION;
        } else if (before.installationStatus() == InstallationStatus.INSTALLED
                && Objects.equals(before.version(), now.version())
                && Objects.equals(before.installLocation(), now.installLocation())) {
            change = ProgramChangeStatus.UNCHANGED;
        } else {
            change = ProgramChangeStatus.CHANGED;
        }
        // 이번에 조회하지 못한 출처의 등록 위치는 사라진 것이 아니므로 유지한다.
        Set<ProgramRegistration> registrations = registrations(entries);
        ProgramRegistration.parse(before.registrations()).stream().filter(scan::isUnverifiable).forEach(registrations::add);
        return installed(requestId, before.programId(), now, registrations, scan, change);
    }

    /** 목록에서 찾지 못한 프로그램. 제거를 확정하지 않으며, 조회하지 못한 것과 목록에 없는 것을 구분한다. */
    private static ProgramObservation missing(long requestId, KnownProgram before, InstalledProgramScan scan) {
        Set<ProgramRegistration> registrations = ProgramRegistration.parse(before.registrations());
        Set<ProgramRegistration> present = new HashSet<>();
        scan.entries().forEach(entry -> present.add(entry.registration()));
        boolean checked = !registrations.isEmpty()
                && registrations.stream().noneMatch(r -> scan.isUnverifiable(r) || present.contains(r));
        boolean suspected = checked && before.installationStatus() == InstallationStatus.INSTALLED;
        return new ProgramObservation(requestId, before.programId(), null, null, InstallationStatus.UNKNOWN,
                checked ? scan.collectedAt() : null, before.registrations(),
                suspected ? ProgramChangeStatus.REMOVAL_SUSPECTED : ProgramChangeStatus.UNKNOWN);
    }

    private static ProgramObservation installed(long requestId, long programId, Entry entry,
            Set<ProgramRegistration> registrations, InstalledProgramScan scan, ProgramChangeStatus change) {
        return new ProgramObservation(requestId, programId, entry.version(), entry.installLocation(),
                InstallationStatus.INSTALLED, scan.collectedAt(), ProgramRegistration.format(registrations), change);
    }

    private static Set<ProgramRegistration> registrations(List<Entry> entries) {
        return entries.stream().map(Entry::registration).collect(Collectors.toCollection(LinkedHashSet::new));
    }
}
