package com.acme.orchestrator;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * CLI by default; {@code serve} starts the REST API (run inspection and approvals) instead.
 */
@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
public class OrchestratorApplication {

    /** git, gh and docker, run as child processes (the release flow and the deployment view). */
    @org.springframework.context.annotation.Bean
    com.acme.orchestrator.support.CommandRunner commandRunner() {
        return com.acme.orchestrator.support.CommandRunner.SYSTEM;
    }

    /** The services' GitHub repositories, with the orchestrator's own clone of each in {@code orchestrator.repos-dir}. */
    @org.springframework.context.annotation.Bean
    com.acme.orchestrator.release.Repositories repositories(com.acme.orchestrator.support.CommandRunner commands,
            @org.springframework.beans.factory.annotation.Value("${orchestrator.repos-dir:repos}") String dir) {
        return new com.acme.orchestrator.release.Repositories(commands, java.nio.file.Path.of(dir));
    }

    public static void main(String[] args) {
        boolean serve = args.length > 0 && args[0].equals("serve");
        var app = new SpringApplicationBuilder(OrchestratorApplication.class)
                .web(serve ? WebApplicationType.SERVLET : WebApplicationType.NONE)
                .logStartupInfo(false)
                .run(args);
        if (!serve) {
            System.exit(org.springframework.boot.SpringApplication.exit(app));
        }
    }
}
