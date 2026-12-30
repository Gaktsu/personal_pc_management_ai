package com.aiagent.core.model;

/** program 행 */
public record Program(
        Long id,
        String name,
        Long createdRequestId,
        RegistrationStatus registrationStatus) {
}
