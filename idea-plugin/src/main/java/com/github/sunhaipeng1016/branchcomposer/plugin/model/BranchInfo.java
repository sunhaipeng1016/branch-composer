package com.github.sunhaipeng1016.branchcomposer.plugin.model;

public class BranchInfo {
    public String name;
    public BranchState state = BranchState.UNMERGED;
    public String shortSha;
    public String commitTime;
    public String author;
    public String subject;

    public BranchInfo(String name) {
        this.name = name;
    }

    public boolean isMerged() {
        return state == BranchState.MERGED;
    }
}