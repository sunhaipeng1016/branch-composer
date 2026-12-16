package com.github.sunhaipeng1016.branchcomposer.plugin;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.github.sunhaipeng1016.branchcomposer.plugin.git.GitExecutor;
import com.github.sunhaipeng1016.branchcomposer.plugin.git.GitExecutor.Result;
import com.github.sunhaipeng1016.branchcomposer.plugin.model.BranchInfo;
import com.github.sunhaipeng1016.branchcomposer.plugin.model.BranchState;
import com.github.sunhaipeng1016.branchcomposer.plugin.model.LogEntry;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryManager;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class BranchComposerService {

    public enum Outcome {
        SUCCESS,
        CONFLICT,
        FAILED
    }

    public static final int CONFLICT_WAITING = 0;
    public static final int CONFLICT_READY = 1;
    public static final int CONFLICT_GONE = 2;

    public static final class MergeResult {
        public final Outcome outcome;
        public final String message;

        public MergeResult(Outcome outcome, String message) {
            this.outcome = outcome;
            this.message = message;
        }
    }

    public static final class Snapshot {
        public String repoRoot = "";
        public String currentBranch = "";
        public String targetBranch = "";
        public String baseBranch = "";
        public boolean merging;
        public boolean targetExists;
        public boolean fetchFailed;
        public int baseAhead;
        public String error;
        public List<BranchInfo> branches = new ArrayList<>();
        public List<String> targetBranches = new ArrayList<>();
    }

    private static final String QUEUE_STATE_FILE = "branchcomposer-rebuild";
    private static final String REPLAY_STATE_FILE = "branchcomposer-replay";
    private static final String EXCLUDED_STATE_FILE = "branchcomposer-excluded";
    private static final String SET_STATE_FILE = "branchcomposer-set";
    private static final String BACKUP_PREFIX = "refs/branchcomposer/backup";
    private static final int BACKUP_KEEP = 10;
    private static final int LONG_TIMEOUT_MS = 10 * 60 * 1000;
    private static final Pattern MERGE_BRANCH =
            Pattern.compile("Merge (?:remote-tracking )?branch '([^']+)'");

    private final Project project;

    public BranchComposerService(Project project) {
        this.project = project;
    }

    private BranchComposerSettings.State settings() {
        return BranchComposerSettings.getInstance(project).getState();
    }

    public File repoRoot() {
        List<GitRepository> repos = GitRepositoryManager.getInstance(project).getRepositories();
        if (!repos.isEmpty()) {
            return new File(repos.get(0).getRoot().getPath());
        }
        String configured = settings().repoPath;
        if (configured != null && !configured.trim().isEmpty()) {
            File configuredRoot = new File(configured.trim());
            if (new File(configuredRoot, ".git").exists()) {
                return configuredRoot;
            }
        }
        for (VirtualFile contentRoot : ProjectRootManager.getInstance(project).getContentRoots()) {
            File found = findGitRoot(new File(contentRoot.getPath()));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static File findGitRoot(File dir) {
        File current = dir;
        for (int depth = 0; depth < 6 && current != null; depth++) {
            if (new File(current, ".git").exists()) {
                return current;
            }
            current = current.getParentFile();
        }
        return null;
    }

    public Snapshot load() {
        Snapshot snapshot = new Snapshot();
        File root = repoRoot();
        if (root == null || !new File(root, ".git").exists()) {
            snapshot.error = "未检测到 Git 仓库，请在「设置」页配置仓库根目录。";
            return snapshot;
        }

        String remote = remote();
        String target = target();
        String base = base();

        snapshot.repoRoot = root.getAbsolutePath();
        snapshot.targetBranch = target;
        snapshot.baseBranch = base;

        GitExecutor git = new GitExecutor(root);
        Result fetch = git.run(LONG_TIMEOUT_MS, "fetch", "--prune", remote);
        snapshot.fetchFailed = !fetch.ok();
        snapshot.currentBranch = git.run("rev-parse", "--abbrev-ref", "HEAD").stdout.trim();
        snapshot.merging = operationInProgress(root);

        String targetRef = remote + "/" + target;
        snapshot.targetExists = git.run("rev-parse", "--verify", targetRef).ok();
        if (!snapshot.targetExists && !git.run("rev-parse", "--verify", remote + "/" + base).ok()) {
            snapshot.error = "远程既没有目标分支 " + targetRef + "，也没有基线分支 " + remote + "/" + base
                    + "，请在「设置」页确认分支名称。";
            return snapshot;
        }

        snapshot.branches = computeBranches(git, remote, target, base, snapshot.targetExists);
        snapshot.targetBranches = new ArrayList<>(readSet(root, target));
        if (snapshot.targetExists) {
            snapshot.baseAhead = revCount(git, targetRef + ".." + remote + "/" + base);
        }
        return snapshot;
    }

    private static int revCount(GitExecutor git, String range) {
        Result result = git.run("rev-list", "--count", range);
        if (!result.ok()) {
            return 0;
        }
        try {
            return Integer.parseInt(result.stdout.trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private List<BranchInfo> computeBranches(GitExecutor git, String remote, String target, String base, boolean targetExists) {
        Map<String, BranchInfo> details = readBranchDetails(git, remote);

        Set<String> skip = new LinkedHashSet<>();
        skip.add(target);
        skip.add("HEAD");

        List<String> candidates = new ArrayList<>();
        for (String name : details.keySet()) {
            if (!skip.contains(name) && !name.equals(base)) {
                candidates.add(name);
            }
        }

        File root = git.getRepoRoot();
        Set<String> set = readSet(root, target);
        Set<String> mergedInto = targetExists
                ? readRefSet(git, remote, target, "--merged")
                : new LinkedHashSet<>();

        List<BranchInfo> ordered = new ArrayList<>();
        BranchInfo baseInfo = details.get(base);
        if (baseInfo == null) {
            baseInfo = new BranchInfo(base);
        }
        baseInfo.state = BranchState.BASELINE;
        ordered.add(baseInfo);
        for (String name : candidates) {
            BranchInfo info = details.get(name);
            if (set.contains(name) || mergedInto.contains(name)) {
                info.state = BranchState.MERGED;
            } else {
                info.state = BranchState.UNMERGED;
            }
            ordered.add(info);
        }
        return ordered;
    }

    private Map<String, BranchInfo> readBranchDetails(GitExecutor git, String remote) {
        Map<String, BranchInfo> map = new LinkedHashMap<>();
        String format = "%(refname:short)\t%(objectname:short)\t"
                + "%(committerdate:format:%Y-%m-%d %H:%M)\t%(authorname)\t%(subject)";
        Result result = git.run("for-each-ref", "refs/remotes/" + remote, "--format=" + format);
        if (!result.ok()) {
            return map;
        }
        String prefix = remote + "/";
        for (String line : result.stdout.split("\n")) {
            if (line.trim().isEmpty()) {
                continue;
            }
            String[] parts = line.split("\t", 5);
            if (parts.length < 5) {
                continue;
            }
            String ref = parts[0].trim();
            if (!ref.startsWith(prefix)) {
                continue;
            }
            String name = ref.substring(prefix.length());
            BranchInfo info = new BranchInfo(name);
            info.shortSha = parts[1];
            info.commitTime = parts[2];
            info.author = parts[3];
            info.subject = parts[4];
            map.put(name, info);
        }
        return map;
    }

    private Set<String> readRefSet(GitExecutor git, String remote, String target, String mode) {
        Set<String> set = new LinkedHashSet<>();
        Result result = git.run("branch", "-r", mode, remote + "/" + target);
        if (!result.ok()) {
            return set;
        }
        String prefix = remote + "/";
        for (String line : result.stdout.split("\n")) {
            String ref = line.trim();
            if (ref.isEmpty() || ref.equals(remote + "/HEAD")) {
                continue;
            }
            if (ref.startsWith(prefix)) {
                set.add(ref.substring(prefix.length()));
            }
        }
        return set;
    }

    public MergeResult applySet(Set<String> desired) {
        File root = repoRoot();
        if (root == null) {
            return new MergeResult(Outcome.FAILED, "未检测到 Git 仓库。");
        }
        GitExecutor git = new GitExecutor(root);
        desired.remove(base());
        Set<String> previous = readSet(root, target());
        Set<String> known = new LinkedHashSet<>(previous);
        known.addAll(desired);
        MergeResult prepared = prepareTarget(git, known);
        if (prepared != null) {
            return prepared;
        }
        String remote = remote();
        for (String branch : desired) {
            if (!git.run("rev-parse", "--verify", remote + "/" + branch).ok()) {
                return new MergeResult(Outcome.FAILED,
                        "远程分支 " + remote + "/" + branch + " 已不存在，请刷新列表后重试。");
            }
        }
        Map<String, List<String>> history = mergeHistory(git);
        for (String branch : previous) {
            if (desired.contains(branch)) {
                continue;
            }
            List<String> shas = history.get(branch);
            if (shas != null && !shas.isEmpty()) {
                appendExcluded(root, branch, shas);
            }
        }
        for (String branch : desired) {
            removeExcluded(root, branch);
        }
        Set<String> set = new LinkedHashSet<>(desired);
        writeSet(root, target(), set);
        return rebuildFromSet(git, set, "已按勾选结果重建 " + target());
    }

    public MergeResult rebuild() {
        File root = repoRoot();
        if (root == null) {
            return new MergeResult(Outcome.FAILED, "未检测到 Git 仓库。");
        }
        GitExecutor git = new GitExecutor(root);
        Set<String> set = readSet(root, target());
        MergeResult prepared = prepareTarget(git, set);
        if (prepared != null) {
            return prepared;
        }
        return rebuildFromSet(git, set, "已重建 " + target());
    }

    private MergeResult rebuildFromSet(GitExecutor git, Set<String> set, String action) {
        File root = git.getRepoRoot();
        String remote = remote();
        String target = target();
        String targetRef = remote + "/" + target;
        String baseRef = remote + "/" + base();

        if (!git.run("rev-parse", "--verify", baseRef).ok()) {
            return new MergeResult(Outcome.FAILED, "远程基础分支 " + baseRef + " 不存在，无法重建 " + target + "。");
        }

        Map<String, List<String>> history = mergeHistory(git);
        List<QueueEntry> queue = new ArrayList<>();
        for (String branch : set) {
            if (git.run("rev-parse", "--verify", remote + "/" + branch).ok()) {
                queue.add(QueueEntry.merge(branch));
                continue;
            }
            List<String> shas = history.get(branch);
            if (shas == null || shas.isEmpty()) {
                shas = readExcluded(root, branch);
            }
            if (shas == null || shas.isEmpty()) {
                return new MergeResult(Outcome.FAILED,
                        "分支 " + branch + " 已不在远程且没有可重放的合并记录，无法重建 " + target + "。");
            }
            queue.add(QueueEntry.replay(branch, shas));
        }

        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        if (git.run("rev-parse", "--verify", targetRef).ok()) {
            git.run("update-ref", BACKUP_PREFIX + "/" + target + "/" + stamp, targetRef);
            pruneBackups(git, target);
        }

        ensureRerere(git);

        Result reset = git.run("reset", "--hard", baseRef);
        if (!reset.ok()) {
            return new MergeResult(Outcome.FAILED,
                    "重建失败：无法将 " + target + " 重置到 " + baseRef + "。\n" + reset.message());
        }

        writeQueue(root, queue);
        return continueRebuild(git, queue, action);
    }

    private MergeResult continueRebuild(GitExecutor git, List<QueueEntry> queue, String action) {
        File root = git.getRepoRoot();
        int reused = 0;
        while (!queue.isEmpty()) {
            QueueEntry entry = queue.get(0);
            if (entry.merge) {
                Result merge = git.run(LONG_TIMEOUT_MS, "merge", "--no-ff", "--no-commit",
                        remote() + "/" + entry.branch);
                if (!merge.ok()) {
                    if (hasConflicts(git)) {
                        queue.remove(0);
                        writeQueue(root, queue);
                        return new MergeResult(Outcome.CONFLICT,
                                "重建 " + target() + " 时，合入 " + entry.branch + " 产生冲突，正在打开 IDEA 原生冲突解决界面。\n"
                                        + "解决完冲突后会自动提交、继续完成剩余分支并推送。");
                    }
                    if (!mergeHeadExists(root)) {
                        git.run("merge", "--abort");
                        return new MergeResult(Outcome.FAILED,
                                "合入 " + entry.branch + " 失败：\n" + merge.message());
                    }
                }
                if (mergeHeadExists(root)) {
                    Result tree = git.run("write-tree");
                    Result headTree = git.run("rev-parse", "HEAD^{tree}");
                    if (tree.ok() && headTree.ok() && tree.stdout.trim().equals(headTree.stdout.trim())) {
                        git.run("merge", "--abort");
                    } else {
                        Result commit = git.run("commit", "--no-edit");
                        if (!commit.ok()) {
                            git.run("merge", "--abort");
                            return new MergeResult(Outcome.FAILED,
                                    "提交合并 " + entry.branch + " 失败：\n" + commit.message());
                        }
                        if (!merge.ok()) {
                            reused++;
                        }
                    }
                }
                queue.remove(0);
                writeQueue(root, queue);
                continue;
            }
            while (!entry.shas.isEmpty()) {
                String sha = entry.shas.get(0);
                Result cherryPick = git.run(LONG_TIMEOUT_MS, "cherry-pick", "-m", "1", "-n",
                        "--allow-empty", sha);
                if (!cherryPick.ok()) {
                    if (hasConflicts(git)) {
                        writeReplay(root, sha);
                        writeQueue(root, queue);
                        return new MergeResult(Outcome.CONFLICT,
                                "重建 " + target() + " 时，重放合并 " + shortSha(sha) + " 产生冲突，正在打开 IDEA 原生冲突解决界面。\n"
                                        + "解决完冲突后会自动提交、继续完成剩余分支并推送。");
                    }
                    git.run("reset", "--hard", "HEAD");
                    entry.shas.remove(0);
                    if (entry.shas.isEmpty()) {
                        queue.remove(0);
                    }
                    writeQueue(root, queue);
                    continue;
                }
                MergeResult step = commitReplayedMerge(git, sha);
                if (step != null) {
                    return step;
                }
                entry.shas.remove(0);
                writeQueue(root, queue);
            }
            queue.remove(0);
            writeQueue(root, queue);
        }
        deleteQueue(root);
        String suffix = reused > 0 ? "（自动复用了 " + reused + " 个分支的历史冲突解决结果）" : "";
        return forcePushAfter(git, action + suffix);
    }

    private void ensureRerere(GitExecutor git) {
        git.run("config", "rerere.enabled", "true");
        git.run("config", "rerere.autoupdate", "true");
    }

    private MergeResult commitReplayedMerge(GitExecutor git, String sha) {
        Result tree = git.run("write-tree");
        if (!tree.ok()) {
            return new MergeResult(Outcome.FAILED, "读取重建结果失败：\n" + tree.message());
        }
        String treeSha = tree.stdout.trim();
        Result headTree = git.run("rev-parse", "HEAD^{tree}");
        if (headTree.ok() && treeSha.equals(headTree.stdout.trim())) {
            git.run("reset", "--hard", "HEAD");
            return null;
        }
        Result secondParent = git.run("rev-parse", sha + "^2");
        if (!secondParent.ok()) {
            return new MergeResult(Outcome.FAILED, "无法解析合并 " + shortSha(sha) + " 的来源分支。");
        }
        Result subject = git.run("log", "-1", "--format=%s", sha);
        String message = subject.stdout.trim();
        if (message.isEmpty()) {
            message = "Merge replay of " + shortSha(sha);
        }
        Result created = git.run("commit-tree", treeSha,
                "-p", "HEAD", "-p", secondParent.stdout.trim(), "-m", message);
        if (!created.ok()) {
            return new MergeResult(Outcome.FAILED, "创建重建提交失败：\n" + created.message());
        }
        Result move = git.run("reset", "--hard", created.stdout.trim());
        if (!move.ok()) {
            return new MergeResult(Outcome.FAILED, "更新 " + target() + " 失败：\n" + move.message());
        }
        return null;
    }

    private void dropReplayedSha(File root, String sha) {
        List<QueueEntry> queue = readQueue(root);
        if (!queue.isEmpty()) {
            QueueEntry head = queue.get(0);
            if (!head.merge && !head.shas.isEmpty() && head.shas.get(0).equals(sha)) {
                head.shas.remove(0);
                if (head.shas.isEmpty()) {
                    queue.remove(0);
                }
                writeQueue(root, queue);
            }
        }
        clearReplay(root);
    }

    public MergeResult finishAndPush() {
        File root = repoRoot();
        if (root == null) {
            return new MergeResult(Outcome.FAILED, "未检测到 Git 仓库。");
        }
        GitExecutor git = new GitExecutor(root);
        ensureRerere(git);

        String replaySha = readReplay(root);
        if (hasConflicts(git)) {
            return new MergeResult(Outcome.FAILED,
                    "冲突还没有全部解决，请先在 IDEA 冲突解决界面处理完毕再提交。");
        }
        if (!replaySha.isEmpty()) {
            if (hasStagedChanges(git)) {
                MergeResult step = commitReplayedMerge(git, replaySha);
                if (step != null) {
                    return step;
                }
            } else {
                git.run("reset", "--hard", "HEAD");
            }
            dropReplayedSha(root, replaySha);
        } else if (mergeInProgress(root)) {
            Result commit = commitNoEdit(git, root);
            if (!commit.ok()) {
                return new MergeResult(Outcome.FAILED, "提交合并失败：\n" + commit.message());
            }
        }
        if (rebuildInProgress(root)) {
            List<QueueEntry> queue = readQueue(root);
            if (queue.isEmpty()) {
                deleteQueue(root);
                return forcePushAfter(git, "已重建 " + target());
            }
            return continueRebuild(git, queue, "已重建 " + target());
        }
        if (hasTrackedChanges(git)) {
            return new MergeResult(Outcome.FAILED,
                    "工作区还有未提交的改动，请先提交或暂存后再推送。");
        }
        if (hasStagedChanges(git)) {
            Result commit = commitNoEdit(git, root);
            if (!commit.ok()) {
                return new MergeResult(Outcome.FAILED, "提交失败：\n" + commit.message());
            }
        }
        return pushAfter(git, "已提交并推送 " + target());
    }

    public String headSha() {
        File root = repoRoot();
        if (root == null) {
            return "";
        }
        Result result = new GitExecutor(root).run("rev-parse", "HEAD");
        return result.ok() ? result.stdout.trim() : "";
    }

    public int conflictProgress(String headAtConflict) {
        File root = repoRoot();
        if (root == null) {
            return CONFLICT_GONE;
        }
        GitExecutor git = new GitExecutor(root);
        if (hasConflicts(git)) {
            return CONFLICT_WAITING;
        }
        if (mergeInProgress(root)) {
            return CONFLICT_READY;
        }
        if (hasStagedChanges(git)) {
            return CONFLICT_READY;
        }
        String head = git.run("rev-parse", "HEAD").stdout.trim();
        if (headAtConflict != null && !headAtConflict.isEmpty()
                && !head.isEmpty() && !head.equals(headAtConflict)) {
            return CONFLICT_READY;
        }
        return CONFLICT_GONE;
    }

    private Result commitNoEdit(GitExecutor git, File root) {
        File lock = new File(root, ".git/index.lock");
        Result last = null;
        for (int attempt = 0; attempt < 12; attempt++) {
            if (lock.exists()) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            last = git.run("commit", "--no-edit");
            if (last.ok() || !lock.exists()) {
                return last;
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return last != null ? last : git.run("commit", "--no-edit");
    }

    private MergeResult pushAfter(GitExecutor git, String action) {
        Result push = git.run(LONG_TIMEOUT_MS, "push", remote(), target());
        if (!push.ok()) {
            return new MergeResult(Outcome.FAILED,
                    action + "，但推送失败：\n" + push.message()
                            + "\n\n本地提交已保留，处理后可点「提交并推送」重试。");
        }
        return new MergeResult(Outcome.SUCCESS, action + "，并已推送到远程。");
    }

    private MergeResult forcePushAfter(GitExecutor git, String action) {
        Result push = git.run(LONG_TIMEOUT_MS, "push", "--force-with-lease", remote(), target());
        if (!push.ok()) {
            return new MergeResult(Outcome.FAILED,
                    action + "，但强制推送失败：\n" + push.message()
                            + "\n\n本地重建结果已保留，处理后可点「提交并推送」重试。");
        }
        return new MergeResult(Outcome.SUCCESS, action + "，并已强制推送到远程。");
    }

    private void pruneBackups(GitExecutor git, String target) {
        Result refs = git.run("for-each-ref", "--sort=-refname", "--format=%(refname)",
                BACKUP_PREFIX + "/" + target);
        if (!refs.ok()) {
            return;
        }
        List<String> names = new ArrayList<>();
        for (String line : refs.stdout.split("\n")) {
            String ref = line.trim();
            if (!ref.isEmpty()) {
                names.add(ref);
            }
        }
        for (int i = BACKUP_KEEP; i < names.size(); i++) {
            git.run("update-ref", "-d", names.get(i));
        }
    }

    private MergeResult prepareTarget(GitExecutor git, Set<String> known) {
        File root = git.getRepoRoot();
        String target = target();
        String remote = remote();
        String targetRef = remote + "/" + target;

        if (target.equals(base())) {
            return new MergeResult(Outcome.FAILED,
                    "目标分支不能与基线分支相同（当前均为 " + target + "）。\n"
                            + "本插件基于基线分支重建目标集成分支，请在「设置」中把目标分支改为 uat-master / uat-main 之类的集成分支名后重试。");
        }

        if (mergeInProgress(root)) {
            return new MergeResult(Outcome.FAILED,
                    "当前有正在进行的合并，请先解决冲突并完成提交，或执行 abort 后再操作。");
        }
        if (revertInProgress(root)) {
            return new MergeResult(Outcome.FAILED,
                    "当前有正在进行的撤销/恢复操作，请先解决冲突并完成提交，或执行 abort 后再操作。");
        }
        if (rebuildInProgress(root)) {
            return new MergeResult(Outcome.FAILED,
                    "当前有未完成的重建操作，请先解决冲突并点「提交并推送」完成，或执行 abort 后再操作。");
        }

        Result fetch = git.run(LONG_TIMEOUT_MS, "fetch", remote, "--prune");
        if (!fetch.ok()) {
            return new MergeResult(Outcome.FAILED,
                    "拉取远程最新状态失败，无法确认 " + targetRef + " 是否已被他人更新，已中止以防覆盖。\n"
                            + fetch.message());
        }
        MergeResult drift = detectRemoteDrift(git, known);
        if (drift != null) {
            return drift;
        }

        String current = git.run("rev-parse", "--abbrev-ref", "HEAD").stdout.trim();
        if (!current.equals(target)) {
            if (hasTrackedChanges(git)) {
                return new MergeResult(Outcome.FAILED,
                        "当前在分支 " + current + "，且有未提交的改动。请先提交或切回 " + target + " 再操作。");
            }
            boolean hasLocal = git.run("rev-parse", "--verify", "refs/heads/" + target).ok();
            boolean hasRemote = git.run("rev-parse", "--verify", targetRef).ok();
            String startPoint = hasRemote ? targetRef : remote + "/" + base();
            // --no-track：git 默认会把新建分支的上游设为起点分支（基线分支），
            // 之后裸 push/pull 或 IDE 按上游推送就会读写基线分支，必须禁止。
            Result checkout = hasLocal
                    ? git.run("checkout", target)
                    : git.run("checkout", "--no-track", "-b", target, startPoint);
            if (!checkout.ok()) {
                return new MergeResult(Outcome.FAILED, "切换到 " + target + " 失败：\n" + checkout.message());
            }
        }
        fixUpstream(git, target, targetRef);

        if (!git.run("rev-parse", "--verify", targetRef).ok()) {
            return null;
        }
        int behind = parseInt(git.run("rev-list", "--count", "HEAD.." + targetRef).stdout);
        int ahead = parseInt(git.run("rev-list", "--count", targetRef + "..HEAD").stdout);
        if (ahead > 0) {
            return new MergeResult(Outcome.FAILED,
                    "本地 " + target + " 有 " + ahead + " 个未推送的提交，与远程不一致。\n"
                            + "请先推送或重置本地分支后再操作，避免把无关提交混入。");
        }
        if (behind > 0) {
            Result ff = git.run("merge", "--ff-only", targetRef);
            if (!ff.ok()) {
                return new MergeResult(Outcome.FAILED, "同步远程 " + target + " 失败：\n" + ff.message());
            }
        }
        return null;
    }

    private void fixUpstream(GitExecutor git, String target, String targetRef) {
        Result tracked = git.run("config", "branch." + target + ".merge");
        if (tracked.ok() && ("refs/heads/" + target).equals(tracked.stdout.trim())) {
            return;
        }
        // 上游缺失或指向了别的分支（如基线分支）：指向远程目标分支；远程目标尚不存在则直接解除跟踪。
        if (git.run("rev-parse", "--verify", targetRef).ok()) {
            git.run("branch", "--set-upstream-to=" + targetRef, target);
        } else {
            git.run("branch", "--unset-upstream", target);
        }
    }

    private MergeResult detectRemoteDrift(GitExecutor git, Set<String> known) {
        File root = git.getRepoRoot();
        String baseRef = remote() + "/" + base();
        String targetRef = remote() + "/" + target();
        if (!git.run("rev-parse", "--verify", targetRef).ok()) {
            return null;
        }
        Result log = git.run("log", baseRef + ".." + targetRef, "--first-parent", "--merges",
                "--format=%s%x09%P");
        if (!log.ok()) {
            return null;
        }
        Map<String, List<String>> excluded = readExcludedAll(root);
        Set<String> unknown = new LinkedHashSet<>();
        List<String> unparsed = new ArrayList<>();
        for (String line : log.stdout.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\t", 2);
            String subject = parts[0].trim();
            String branch = extractBranch(subject);
            if (branch == null) {
                branch = resolveBranchBySecondParent(git, parts.length > 1 ? parts[1] : "");
            }
            if (branch == null) {
                unparsed.add(subject.isEmpty() ? "(无提交说明)" : subject);
                continue;
            }
            if (known.contains(branch) || excluded.containsKey(branch)) {
                continue;
            }
            unknown.add(branch);
        }
        if (unknown.isEmpty() && unparsed.isEmpty()) {
            return null;
        }
        StringBuilder message = new StringBuilder("远程 " + targetRef + " 中检测到插件未记录的合并");
        if (!unknown.isEmpty()) {
            message.append("：").append(String.join("、", unknown));
        }
        if (!unparsed.isEmpty()) {
            message.append(unknown.isEmpty() ? "：" : "；另有 ")
                    .append(unparsed.size()).append(" 个合并提交无法识别来源分支（")
                    .append(String.join(" / ", unparsed.subList(0, Math.min(unparsed.size(), 3))));
            if (unparsed.size() > 3) {
                message.append(" 等");
            }
            message.append("）");
        }
        message.append("。\n可能是他人在远程直接合入了其它分支。为避免重建时覆盖这些改动，已中止本次操作。\n")
                .append("请先点「刷新」查看最新清单：若需保留这些分支，请把它们加入清单；确认不需要后再重试。");
        return new MergeResult(Outcome.FAILED, message.toString());
    }

    private String resolveBranchBySecondParent(GitExecutor git, String parents) {
        String[] shas = parents.trim().split(" ");
        if (shas.length < 2) {
            return null;
        }
        Result result = git.run("name-rev", "--name-only", "--refs=refs/remotes/" + remote() + "/*",
                shas[1].trim());
        if (!result.ok()) {
            return null;
        }
        String name = result.stdout.trim();
        int cut = -1;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '~' || c == '^') {
                cut = i;
                break;
            }
        }
        if (cut >= 0) {
            name = name.substring(0, cut);
        }
        String branch = stripRemotePrefix(name);
        if (branch == null || branch.isEmpty() || branch.equals(base()) || branch.equals(target())) {
            return null;
        }
        return branch;
    }

    private String stripRemotePrefix(String name) {
        String plain = remote() + "/";
        String full = "remotes/" + plain;
        if (name.startsWith(full)) {
            return name.substring(full.length());
        }
        if (name.startsWith(plain)) {
            return name.substring(plain.length());
        }
        return null;
    }

    private boolean mergeInProgress(File root) {
        return new File(root, ".git/MERGE_HEAD").exists()
                || new File(root, ".git/CHERRY_PICK_HEAD").exists();
    }

    private boolean revertInProgress(File root) {
        return new File(root, ".git/REVERT_HEAD").exists()
                || new File(root, ".git/sequencer/todo").exists();
    }

    private boolean rebuildInProgress(File root) {
        return new File(root, ".git/" + QUEUE_STATE_FILE).exists();
    }

    private boolean operationInProgress(File root) {
        return mergeInProgress(root) || revertInProgress(root) || rebuildInProgress(root);
    }

    private boolean hasConflicts(GitExecutor git) {
        Result result = git.run("diff", "--name-only", "--diff-filter=U");
        return result.ok() && !result.stdout.trim().isEmpty();
    }

    private static String shortSha(String sha) {
        return sha.length() > 7 ? sha.substring(0, 7) : sha;
    }

    private boolean mergeHeadExists(File root) {
        return new File(root, ".git/MERGE_HEAD").exists();
    }

    private static final class QueueEntry {
        final boolean merge;
        final String branch;
        final List<String> shas;

        private QueueEntry(boolean merge, String branch, List<String> shas) {
            this.merge = merge;
            this.branch = branch;
            this.shas = shas;
        }

        static QueueEntry merge(String branch) {
            return new QueueEntry(true, branch, new ArrayList<>());
        }

        static QueueEntry replay(String branch, List<String> shas) {
            return new QueueEntry(false, branch, new ArrayList<>(shas));
        }
    }

    private void writeQueue(File root, List<QueueEntry> queue) {
        File file = new File(root, ".git/" + QUEUE_STATE_FILE);
        if (queue.isEmpty()) {
            try {
                Files.write(file.toPath(), new byte[0]);
            } catch (Exception ignored) {
            }
            return;
        }
        StringBuilder builder = new StringBuilder();
        for (QueueEntry entry : queue) {
            if (entry.merge) {
                builder.append("M\t").append(entry.branch).append('\n');
            } else {
                builder.append("R\t").append(entry.branch).append('\t')
                        .append(String.join(",", entry.shas)).append('\n');
            }
        }
        try {
            Files.write(file.toPath(), builder.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private List<QueueEntry> readQueue(File root) {
        List<QueueEntry> queue = new ArrayList<>();
        File file = new File(root, ".git/" + QUEUE_STATE_FILE);
        if (!file.exists()) {
            return queue;
        }
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] parts = trimmed.split("\t", 3);
                if (parts.length < 2) {
                    continue;
                }
                if ("M".equals(parts[0])) {
                    queue.add(QueueEntry.merge(parts[1]));
                } else if ("R".equals(parts[0])) {
                    List<String> shas = new ArrayList<>();
                    if (parts.length >= 3 && !parts[2].trim().isEmpty()) {
                        for (String sha : parts[2].split(",")) {
                            if (!sha.trim().isEmpty()) {
                                shas.add(sha.trim());
                            }
                        }
                    }
                    queue.add(QueueEntry.replay(parts[1], shas));
                }
            }
        } catch (Exception ignored) {
        }
        return queue;
    }

    private void deleteQueue(File root) {
        File file = new File(root, ".git/" + QUEUE_STATE_FILE);
        if (file.exists()) {
            file.delete();
        }
        clearReplay(root);
    }

    private void writeReplay(File root, String sha) {
        try {
            Files.write(new File(root, ".git/" + REPLAY_STATE_FILE).toPath(),
                    sha.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private String readReplay(File root) {
        File file = new File(root, ".git/" + REPLAY_STATE_FILE);
        if (!file.exists()) {
            return "";
        }
        try {
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private void clearReplay(File root) {
        File file = new File(root, ".git/" + REPLAY_STATE_FILE);
        if (file.exists()) {
            file.delete();
        }
    }

    private Map<String, List<String>> mergeHistory(GitExecutor git) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        String baseRef = remote() + "/" + base();
        String targetRef = remote() + "/" + target();
        Result log = git.run("log", baseRef + ".." + targetRef, "--first-parent", "--merges",
                "--reverse", "--format=%H%x09%P%x09%s");
        if (!log.ok()) {
            return map;
        }
        for (String line : log.stdout.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\t", 3);
            if (parts.length < 2) {
                continue;
            }
            String sha = parts[0].trim();
            String branch = extractBranch(parts.length > 2 ? parts[2] : "");
            if (branch == null) {
                branch = resolveBranchBySecondParent(git, parts[1]);
            }
            if (branch == null || sha.isEmpty()) {
                continue;
            }
            map.computeIfAbsent(branch, key -> new ArrayList<>()).add(sha);
        }
        return map;
    }

    private String extractBranch(String subject) {
        Matcher matcher = MERGE_BRANCH.matcher(subject);
        if (!matcher.find()) {
            return null;
        }
        String name = matcher.group(1);
        String prefix = remote() + "/";
        return name.startsWith(prefix) ? name.substring(prefix.length()) : name;
    }

    private Map<String, Set<String>> readAllSets(File root) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        File file = new File(root, ".git/" + SET_STATE_FILE);
        if (!file.exists()) {
            return map;
        }
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                int tab = line.indexOf('\t');
                if (tab < 0) {
                    continue;
                }
                String target = line.substring(0, tab);
                String branch = line.substring(tab + 1).trim();
                map.computeIfAbsent(target, key -> new LinkedHashSet<>());
                if (!branch.isEmpty()) {
                    map.get(target).add(branch);
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private Set<String> readSet(File root, String target) {
        Map<String, Set<String>> all = readAllSets(root);
        if (all.containsKey(target)) {
            return all.get(target);
        }
        Set<String> set = new LinkedHashSet<>();
        Map<String, List<String>> excluded = readExcludedAll(root);
        for (String branch : mergeHistory(new GitExecutor(root)).keySet()) {
            if (!excluded.containsKey(branch)) {
                set.add(branch);
            }
        }
        return set;
    }

    private void writeSet(File root, String target, Set<String> set) {
        Map<String, Set<String>> all = readAllSets(root);
        all.put(target, set);
        File file = new File(root, ".git/" + SET_STATE_FILE);
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, Set<String>> entry : all.entrySet()) {
            if (entry.getValue().isEmpty()) {
                builder.append(entry.getKey()).append('\t').append('\n');
                continue;
            }
            for (String branch : entry.getValue()) {
                builder.append(entry.getKey()).append('\t').append(branch).append('\n');
            }
        }
        try {
            Files.write(file.toPath(), builder.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private void appendExcluded(File root, String branch, List<String> shas) {
        Map<String, List<String>> map = readExcludedAll(root);
        List<String> existing = map.computeIfAbsent(branch, key -> new ArrayList<>());
        boolean changed = false;
        for (String sha : shas) {
            if (!existing.contains(sha)) {
                existing.add(sha);
                changed = true;
            }
        }
        if (!changed) {
            return;
        }
        File file = new File(root, ".git/" + EXCLUDED_STATE_FILE);
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, List<String>> entry : map.entrySet()) {
            for (String sha : entry.getValue()) {
                builder.append(entry.getKey()).append('\t').append(sha).append('\n');
            }
        }
        try {
            Files.write(file.toPath(), builder.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private Map<String, List<String>> readExcludedAll(File root) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        File file = new File(root, ".git/" + EXCLUDED_STATE_FILE);
        if (!file.exists()) {
            return map;
        }
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                int tab = line.indexOf('\t');
                if (tab <= 0) {
                    continue;
                }
                String branch = line.substring(0, tab).trim();
                String sha = line.substring(tab + 1).trim();
                if (branch.isEmpty() || sha.isEmpty()) {
                    continue;
                }
                map.computeIfAbsent(branch, key -> new ArrayList<>()).add(sha);
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private List<String> readExcluded(File root, String branch) {
        List<String> shas = readExcludedAll(root).get(branch);
        return shas == null ? new ArrayList<>() : shas;
    }

    private void removeExcluded(File root, String branch) {
        Map<String, List<String>> map = readExcludedAll(root);
        if (map.remove(branch) == null) {
            return;
        }
        File file = new File(root, ".git/" + EXCLUDED_STATE_FILE);
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, List<String>> entry : map.entrySet()) {
            for (String sha : entry.getValue()) {
                builder.append(entry.getKey()).append('\t').append(sha).append('\n');
            }
        }
        try {
            if (builder.length() == 0) {
                if (file.exists()) {
                    file.delete();
                }
                return;
            }
            Files.write(file.toPath(), builder.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private boolean hasStagedChanges(GitExecutor git) {
        Result diff = git.run("diff", "--cached", "--quiet");
        return diff.exitCode == 1;
    }

    private boolean hasTrackedChanges(GitExecutor git) {
        Result status = git.run("status", "--porcelain");
        if (!status.ok()) {
            return true;
        }
        for (String line : status.stdout.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (!trimmed.startsWith("??")) {
                return true;
            }
        }
        return false;
    }

    private static int parseInt(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private String remote() {
        String value = settings().remote;
        return value == null || value.trim().isEmpty() ? "origin" : value.trim();
    }

    private String target() {
        String value = settings().targetBranch;
        return value == null || value.trim().isEmpty() ? "uat-master" : value.trim();
    }

    private String base() {
        String value = settings().baseBranch;
        return value == null || value.trim().isEmpty() ? "master" : value.trim();
    }

    public List<LogEntry> mergeLog(int limit) {
        return readLog("--merges", limit);
    }

    public List<LogEntry> commitLog(int limit) {
        return readLog(null, limit);
    }

    private List<LogEntry> readLog(String extra, int limit) {
        List<LogEntry> entries = new ArrayList<>();
        File root = repoRoot();
        if (root == null) {
            return entries;
        }
        GitExecutor git = new GitExecutor(root);
        String ref = remote() + "/" + target();

        List<String> args = new ArrayList<>();
        args.add("log");
        args.add(ref);
        args.add("--max-count=" + limit);
        args.add("--format=%h\t%an\t%ad\t%s");
        args.add("--date=format:%Y-%m-%d %H:%M");
        if (extra != null) {
            args.add(extra);
        }
        Result result = git.run(args.toArray(new String[0]));
        if (!result.ok()) {
            return entries;
        }
        for (String line : result.stdout.split("\n")) {
            if (line.trim().isEmpty()) {
                continue;
            }
            String[] parts = line.split("\t", 4);
            if (parts.length < 4) {
                continue;
            }
            LogEntry entry = new LogEntry();
            entry.sha = parts[0];
            entry.author = parts[1];
            entry.time = parts[2];
            entry.subject = parts[3];
            entries.add(entry);
        }
        return entries;
    }
}