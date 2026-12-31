package com.aiagent.application;

import com.aiagent.core.database.DatabaseConfiguration;
import com.aiagent.core.program.InstalledProgramConfiguration;
import com.aiagent.core.repository.CoreRepositoryConfiguration;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@Import({DatabaseConfiguration.class, CoreRepositoryConfiguration.class, InstalledProgramConfiguration.class})
public class PcCleanupApplication {

    public static void main(String[] args) {
        SpringApplication.run(PcCleanupApplication.class, args);
    }
}
