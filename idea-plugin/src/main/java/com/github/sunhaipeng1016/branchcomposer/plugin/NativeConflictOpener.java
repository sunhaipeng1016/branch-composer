package com.github.sunhaipeng1016.branchcomposer.plugin;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vcs.FileStatus;
import com.intellij.openapi.vcs.changes.Change;
import com.intellij.openapi.vcs.changes.ChangeListManager;
import com.intellij.openapi.vcs.changes.InvokeAfterUpdateMode;
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager;
import com.intellij.openapi.vfs.VirtualFile;
import git4idea.merge.GitConflictResolver;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryManager;

import java.util.ArrayList;
import java.util.List;

public final class NativeConflictOpener {

    private static final Logger LOG = Logger.getInstance(NativeConflictOpener.class);

    private NativeConflictOpener() {
    }

    public static void open(Project project, boolean quietIfNone) {
        VcsDirtyScopeManager.getInstance(project).markEverythingDirty();
        ChangeListManager.getInstance(project).invokeAfterUpdate(
                () -> ApplicationManager.getApplication().invokeLater(
                        () -> scanAndMerge(project, quietIfNone), ModalityState.any()),
                InvokeAfterUpdateMode.SYNCHRONOUS_NOT_CANCELLABLE,
                "Branch Composer",
                ModalityState.any());
    }

    private static boolean isConflict(FileStatus status) {
        return status != null
                && (status.equals(FileStatus.MERGED_WITH_CONFLICTS)
                || status.equals(FileStatus.MERGED_WITH_BOTH_CONFLICTS)
                || status.equals(FileStatus.MERGED_WITH_PROPERTY_CONFLICTS));
    }

    private static void scanAndMerge(Project project, boolean quietIfNone) {
        int conflictCount = 0;
        for (Change change : ChangeListManager.getInstance(project).getAllChanges()) {
            if (isConflict(change.getFileStatus())) {
                conflictCount++;
            }
        }

        List<GitRepository> repos = GitRepositoryManager.getInstance(project).getRepositories();
        LOG.info("[BranchComposer] conflictFiles=" + conflictCount + ", repositories=" + repos.size());

        if (repos.isEmpty()) {
            Messages.showWarningDialog(project,
                    "当前项目没有任何 Git 仓库映射。\n请在 Settings > Version Control 中确认目录已映射为 Git。",
                    "Branch Composer");
            return;
        }

        if (conflictCount == 0) {
            if (!quietIfNone) {
                Messages.showInfoMessage(project,
                        "当前项目没有未解决的冲突（已检查 " + repos.size() + " 个 Git 仓库）。",
                        "Branch Composer");
            }
            return;
        }

        List<VirtualFile> roots = new ArrayList<>();
        for (GitRepository repo : repos) {
            roots.add(repo.getRoot());
        }

        GitConflictResolver.Params params = new GitConflictResolver.Params(project)
                .setMergeDescription("Branch Composer: 解决合并冲突");

        new GitConflictResolver(project, roots, params).mergeNoProceedInBackground();
    }
}