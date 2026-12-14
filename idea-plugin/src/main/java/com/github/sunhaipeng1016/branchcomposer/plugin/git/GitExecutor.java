package com.github.sunhaipeng1016.branchcomposer.plugin.git;

import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.execution.process.CapturingProcessHandler;
import com.intellij.execution.process.ProcessOutput;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class GitExecutor {

    private static final String[] GIT_CANDIDATES = {
            "git",
            "/usr/bin/git",
            "/usr/local/bin/git",
            "/opt/homebrew/bin/git"
    };

    private final File repoRoot;

    public GitExecutor(File repoRoot) {
        this.repoRoot = repoRoot;
    }

    public File getRepoRoot() {
        return repoRoot;
    }

    public Result run(String... args) {
        return run(120000, args);
    }

    public Result run(int timeoutMs, String... args) {
        List<String> command = new ArrayList<>();
        command.add(resolveGit());
        for (String arg : args) {
            command.add(arg);
        }

        GeneralCommandLine commandLine = new GeneralCommandLine(command);
        commandLine.setWorkDirectory(repoRoot.getAbsolutePath());
        commandLine.setCharset(StandardCharsets.UTF_8);
        commandLine.getEnvironment().put("GIT_EDITOR", "true");
        commandLine.getEnvironment().put("GIT_MERGE_AUTOEDIT", "no");
        commandLine.getEnvironment().put("GIT_TERMINAL_PROMPT", "0");

        try {
            CapturingProcessHandler handler = new CapturingProcessHandler(commandLine);
            ProcessOutput output = handler.runProcess(timeoutMs);
            return new Result(output.getExitCode(), output.getStdout(), output.getStderr());
        } catch (Exception e) {
            return new Result(-1, "", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static String resolveGit() {
        for (String candidate : GIT_CANDIDATES) {
            if (candidate.contains("/")) {
                if (new File(candidate).canExecute()) {
                    return candidate;
                }
            } else {
                return candidate;
            }
        }
        return "git";
    }

    public static final class Result {
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        public Result(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
        }

        public boolean ok() {
            return exitCode == 0;
        }

        public String message() {
            String text = stderr.trim().isEmpty() ? stdout.trim() : stderr.trim();
            return text.isEmpty() ? ("git 退出码 " + exitCode) : text;
        }
    }
}