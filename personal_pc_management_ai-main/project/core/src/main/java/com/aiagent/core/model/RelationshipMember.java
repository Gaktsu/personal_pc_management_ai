package com.aiagent.core.model;

/** 관계에 참여한 대상과 역할. 임시 관계와 확정 관계가 함께 사용한다. */
public record RelationshipMember(
        long targetId,
        String role) {
}
