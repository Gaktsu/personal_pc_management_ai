package com.aiagent.core.model;

/** relationship 행: 확정 관계 */
public record Relationship(
        Long id,
        String relationshipKey,
        String relationshipType,
        String reasoning,
        LinkValidity validityStatus) {
}
