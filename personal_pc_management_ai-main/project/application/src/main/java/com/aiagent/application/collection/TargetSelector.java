package com.aiagent.application.collection;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.aiagent.application.finalization.PreviousJudgementReviewer.Review;
import com.aiagent.application.repository.RequestSnapshot;
import com.aiagent.core.model.ChangeStatus;
import com.aiagent.core.model.ProtectionStatus;
import com.aiagent.core.model.ScanStatus;
import com.aiagent.core.model.Target;
import com.aiagent.core.model.TargetObservation;
import com.aiagent.core.model.TargetType;

/**
 * 요청의 관찰값으로 분석할 대상을 고른다. DB와 파일 시스템에 접근하지 않는다.
 *
 * <p>상위 디렉토리부터 보고, 대상으로 고른 디렉토리의 하위는 따로 고르지 않는다. 다만 여러 프로그램의 데이터가 섞인
 * 폴더와, 보호 대상이나 보호 여부를 모르는 항목을 포함한 폴더는 하나의 판단을 내릴 수 없으므로 그 하위에서 고른다.
 * 용량을 비교하고 정렬할 때는 시스템 보호 대상의 용량을 뺀다.
 */
final class TargetSelector {

    /** 드라이브 바로 아래에서 여러 프로그램이나 사용자의 데이터를 담는 폴더 */
    private static final Set<String> CONTAINER_NAMES = Set.of("users", "program files", "program files (x86)",
            "programdata");
    private static final Set<String> APP_DATA_NAMES = Set.of("local", "locallow", "roaming");

    private final RequestSnapshot s;
    private final Review review;
    /** 대소문자를 구분하는 디렉토리에서는 이름의 대소문자만 다른 항목이 따로 존재하므로 Path가 아니라 문자열로 구분한다. */
    private final Map<String, Node> nodes = new HashMap<>();

    private static final class Node {

        private final Target target;
        private final Path path;
        private final TargetObservation observation;
        private Node parent;
        private long childDirectoryBytes;
        private long childCandidateBytes;
        private boolean containsGeneral;
        /** 이 디렉토리의 판단이 하위 전체를 대표하면 true */
        private boolean covering;

        Node(Target target, TargetObservation observation) {
            this.target = target;
            this.path = Path.of(target.absolutePath());
            this.observation = observation;
        }

        long size() {
            return observation.sizeBytes() == null ? 0 : observation.sizeBytes();
        }
    }

    /**
     * @param snapshot 탐색 결과가 기록된 요청
     * @param review 기존 판단과 저장 장치의 검토 결과
     */
    TargetSelector(RequestSnapshot snapshot, Review review) {
        this.s = snapshot;
        this.review = review;
    }

    SelectionResult select() {
        Map<Long, TargetSelection> decisions = new TreeMap<>();
        List<Node> selected = new ArrayList<>();
        for (Node node : topDown()) {
            TargetSelection decision = decide(node);
            decisions.put(node.target.id(), decision);
            if (decision.outcome() == TargetSelection.Outcome.SELECTED) {
                selected.add(node);
            }
        }
        selected.sort(Comparator.comparingLong((Node node) -> node.observation.candidateBytes()).reversed()
                .thenComparing(node -> node.target.id()));
        return new SelectionResult(false, selected.stream().map(node -> node.target.id()).toList(), decisions);
    }

    /** 상위 디렉토리가 하위보다 앞에 오도록 정렬하고 상하위를 연결한다. */
    private List<Node> topDown() {
        List<Node> ordered = new ArrayList<>();
        s.observations().forEach((id, observation) -> ordered.add(new Node(s.targets().get(id), observation)));
        ordered.sort(Comparator.comparingInt(node -> node.target.absolutePath().length()));
        for (Node node : ordered) {
            // 같은 경로의 삭제된 대상과 새 대상이 함께 있으면 현재 존재하는 대상만 상위가 될 수 있다.
            if (node.observation.changeStatus() != ChangeStatus.DELETED_CONFIRMED) {
                nodes.put(node.target.absolutePath(), node);
            }
        }
        for (Node node : ordered) {
            for (Path p = node.path.getParent(); p != null && node.parent == null; p = p.getParent()) {
                node.parent = nodes.get(p.toString());
            }
        }
        for (Node node : ordered.reversed()) {
            if (node.parent == null || node.target.type() != TargetType.DIRECTORY
                    || node.observation.changeStatus() == ChangeStatus.DELETED_CONFIRMED) {
                continue;
            }
            node.parent.childDirectoryBytes += node.size();
            node.parent.childCandidateBytes += node.observation.candidateBytes();
            node.parent.containsGeneral |= node.containsGeneral
                    || node.observation.protectionStatus() == ProtectionStatus.GENERAL;
        }
        return ordered;
    }

    private TargetSelection decide(Node node) {
        TargetObservation o = node.observation;
        long id = node.target.id();
        boolean container = isContainer(node);
        boolean coveredByParent = node.parent != null && node.parent.covering;
        node.covering = coveredByParent;
        if (o.changeStatus() == ChangeStatus.DELETED_CONFIRMED) {
            return TargetSelection.DELETED;
        }
        if (o.protectionStatus() == ProtectionStatus.PROTECTED) {
            return TargetSelection.PROTECTED;
        }
        // 지문이 없으면 이번 판단을 확정할 수 없으므로 분석하지 않고, 완전하게 관찰한 하위에서 대상을 찾는다.
        if (o.scanStatus() != ScanStatus.SUCCESS || o.metadataHash() == null) {
            return TargetSelection.NOT_OBSERVED;
        }
        if (review.volumeUnverified().contains(id)) {
            return TargetSelection.VOLUME_UNVERIFIED;
        }
        if (o.candidateBytes() < s.request().minSizeBytes()) {
            return TargetSelection.BELOW_MINIMUM;
        }
        // 하위 전체의 보호 여부를 모르는 폴더는 나눌 수 있는 안전한 하위가 없으므로 용도 확인을 위해 그 폴더를 분석한다.
        boolean guarded = o.containsGuarded()
                && (o.protectionStatus() == ProtectionStatus.GENERAL || node.containsGeneral);
        if (review.reusable().contains(id)) {
            node.covering |= !container && !guarded;
            return TargetSelection.REUSED;
        }
        if (guarded) {
            return TargetSelection.CONTAINS_GUARDED;
        }
        if (s.previousResults().containsKey(id)) {
            node.covering |= !container;
            return TargetSelection.REANALYZE;
        }
        if (coveredByParent || node.target.type() == TargetType.FILE && node.parent != null) {
            return TargetSelection.COVERED_BY_PARENT;
        }
        if (container && o.candidateBytes() - node.childCandidateBytes < Math.max(1, s.request().minSizeBytes())) {
            return TargetSelection.CONTAINER;
        }
        node.covering = !container;
        return TargetSelection.ANALYZE_NEW;
    }

    private boolean isContainer(Node node) {
        if (node.target.type() != TargetType.DIRECTORY || node.childDirectoryBytes == 0) {
            return false;
        }
        Path path = node.path;
        int depth = path.getNameCount();
        if (node.target.absolutePath().equals(s.request().rootPath()) || depth == 0
                || node.observation.protectionStatus() == ProtectionStatus.UNKNOWN && node.containsGeneral) {
            return true;
        }
        String top = lower(path.getName(0));
        if (depth == 1) {
            return CONTAINER_NAMES.contains(top);
        }
        // Users\이름, Users\이름\AppData, Users\이름\AppData\Local 등
        return top.equals("users") && (depth == 2 || lower(path.getName(2)).equals("appdata")
                && (depth == 3 || depth == 4 && APP_DATA_NAMES.contains(lower(path.getName(3)))));
    }

    private static String lower(Path name) {
        return name.toString().toLowerCase(Locale.ROOT);
    }
}
