package com.aiagent.application.finalization;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.aiagent.application.finalization.RequestResultView.ByteTotal;
import com.aiagent.core.model.DecisionStatus;

/**
 * 관찰한 용량으로 예상 확보 용량을 계산한다 (설계 5.8).
 *
 * <p>대상마다 하위의 다른 판단 대상을 뺀 고유 용량을 구하고, 같은 판단끼리만 더한다. 따라서 상위와 하위가 모두
 * 후보여도 중복되지 않고, 후보 폴더 안의 비후보나 보류 대상 용량은 제외된다.
 */
final class ReclaimableCalculator {

    /**
     * 판단 대상.
     *
     * @param path     절대 경로
     * @param size     완전하게 확인한 용량. 일부만 확인했거나 미확인이면 null
     * @param decision 확인된 판단. 보호 대상이거나 확정할 수 없는 판단이면 null
     */
    record Item(long targetId, String path, Long size, DecisionStatus decision) {
    }

    private record Node(Item item, List<Node> children) {
    }

    private final List<Node> roots = new ArrayList<>();
    private final Map<Long, Node> nodes = new HashMap<>();

    /**
     * 경로 포함 관계로 대상을 연결한다.
     *
     * @param items 판단 대상. 용량에서 제외해야 하는 보호 대상과 미확정 대상도 포함해야 한다
     */
    ReclaimableCalculator(List<Item> items) {
        List<Item> shortestFirst = items.stream().sorted(Comparator.comparingInt((Item item) -> item.path().length())
                .thenComparing(Item::targetId)).toList();
        Map<String, Node> byPath = new HashMap<>();
        for (Item item : shortestFirst) {
            Node node = new Node(item, new ArrayList<>());
            Node parent = null;
            for (String path = Paths.parent(item.path()); path != null && parent == null; path = Paths.parent(path)) {
                parent = byPath.get(path);
            }
            (parent == null ? roots : parent.children()).add(node);
            byPath.put(item.path(), node);
            nodes.put(item.targetId(), node);
        }
    }

    /**
     * 대상 하나를 정리할 때의 예상 확보 용량을 구한다.
     *
     * @param targetId 대상 ID
     * @return 예상 확보 용량. 정리 가능 판단이 아니거나 용량이 불확실하면 null
     */
    Long reclaimableBytes(long targetId) {
        Node node = nodes.get(targetId);
        if (node == null || !isReclaimable(node.item().decision())) {
            return null;
        }
        ByteTotal total = sum(node, node.item().decision());
        return total.incomplete() ? null : total.knownBytes();
    }

    /**
     * 같은 판단을 받은 모든 대상의 용량을 중복 없이 더한다.
     *
     * @param decision 합산할 판단
     * @return 용량 합계
     */
    ByteTotal total(DecisionStatus decision) {
        return add(roots, decision, new ByteTotal(0, false));
    }

    private static boolean isReclaimable(DecisionStatus decision) {
        return decision == DecisionStatus.CANDIDATE || decision == DecisionStatus.PROGRAM_REMOVAL_ONLY;
    }

    private static ByteTotal sum(Node node, DecisionStatus decision) {
        ByteTotal own = node.item().decision() == decision ? ownBytes(node) : new ByteTotal(0, false);
        return add(node.children(), decision, own);
    }

    private static ByteTotal add(List<Node> nodes, DecisionStatus decision, ByteTotal start) {
        ByteTotal total = start;
        for (Node node : nodes) {
            ByteTotal child = sum(node, decision);
            total = new ByteTotal(total.knownBytes() + child.knownBytes(), total.incomplete() || child.incomplete());
        }
        return total;
    }

    /** 하위 판단 대상을 뺀 용량. 하나라도 미확인이거나 하위 합이 더 크면 확정할 수 없다. */
    private static ByteTotal ownBytes(Node node) {
        Long remaining = node.item().size();
        for (Node child : node.children()) {
            if (remaining == null || child.item().size() == null) {
                return new ByteTotal(0, true);
            }
            remaining -= child.item().size();
        }
        return remaining == null || remaining < 0 ? new ByteTotal(0, true) : new ByteTotal(remaining, false);
    }
}
