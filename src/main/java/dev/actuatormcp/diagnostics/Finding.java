package dev.actuatormcp.diagnostics;

/**
 * Something worth knowing about an application, with the numbers behind it.
 *
 * @param area     what it is about: health, memory, gc, cpu, threads, database, http, uptime
 * @param evidence the readings that led to it
 * @param next     what to look at next, often another tool
 */
public record Finding(Severity severity, String area, String message, String evidence, String next) {

    public enum Severity { CRITICAL, WARNING, INFO }
}
