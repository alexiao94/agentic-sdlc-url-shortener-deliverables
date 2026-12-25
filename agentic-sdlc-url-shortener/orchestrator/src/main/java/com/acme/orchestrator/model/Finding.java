package com.acme.orchestrator.model;

/**
 * A policy or review finding.
 *
 * @param severity CRITICAL safe-stops the run, BLOCK rejects the change, APPROVAL forces a human checkpoint, WARN is
 *                 reported only
 */
public record Finding(String rule, Severity severity, String path, int line, String message) {

    public enum Severity { WARN, APPROVAL, BLOCK, CRITICAL }

    @Override
    public String toString() {
        return "[" + severity + "] " + rule + " " + (path == null ? "" : path + (line > 0 ? ":" + line : "") + " ")
                + "- " + message;
    }
}
