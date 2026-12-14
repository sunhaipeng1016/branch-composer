package com.github.sunhaipeng1016.branchcomposer.plugin;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

@State(name = "BranchComposerSettings", storages = @Storage("branch-composer.xml"))
public final class BranchComposerSettings implements PersistentStateComponent<BranchComposerSettings.State> {

    public static class State {
        public String repoPath = "";
        public String baseBranch = "master";
        public String targetBranch = "uat-master";
        public String remote = "origin";
    }

    private State state = new State();

    public static BranchComposerSettings getInstance(Project project) {
        return project.getService(BranchComposerSettings.class);
    }

    @Override
    public State getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull State state) {
        this.state = state;
    }
}