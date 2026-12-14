package com.github.sunhaipeng1016.branchcomposer.plugin.ui;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.JBUI;
import com.github.sunhaipeng1016.branchcomposer.plugin.BranchComposerService;
import com.github.sunhaipeng1016.branchcomposer.plugin.BranchComposerSettings;
import com.github.sunhaipeng1016.branchcomposer.plugin.git.GitExecutor;
import com.github.sunhaipeng1016.branchcomposer.plugin.git.GitExecutor.Result;
import git4idea.repo.GitRepository;

import javax.swing.JButton;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.event.ActionListener;
import java.io.File;

public class SettingsPanel extends JPanel {

    private final Project project;
    private final BranchComposerService service;
    private final Runnable onSaved;

    private final JBTextField repoPathField = new JBTextField();
    private final JBTextField baseBranchField = new JBTextField();
    private final JBTextField targetBranchField = new JBTextField();
    private final JBTextField remoteField = new JBTextField();
    private final JBLabel detectedRepoLabel = new JBLabel();

    public SettingsPanel(Project project, BranchComposerService service, Runnable onSaved) {
        super(new BorderLayout());
        this.project = project;
        this.service = service;
        this.onSaved = onSaved;
        buildUi();
        loadFromState();
        detectAndFill();
        project.getMessageBus().connect(project)
                .subscribe(GitRepository.GIT_REPO_CHANGE, repository -> detectAndFill());
    }

    @Override
    public void addNotify() {
        super.addNotify();
        detectAndFill();
    }

    private void buildUi() {
        repoPathField.getEmptyText().setText("留空则自动使用当前项目仓库");
        baseBranchField.getEmptyText().setText("例如 master");
        targetBranchField.getEmptyText().setText("必须为 uat-master");
        remoteField.getEmptyText().setText("例如 origin");
        detectedRepoLabel.setCopyable(true);

        JButton saveButton = new JButton("保存配置");
        saveButton.addActionListener(event -> save());

        ActionLink redetectLink = new ActionLink("重新检测", (ActionListener) event -> detectAndFill());

        JPanel detectedBox = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        detectedBox.setOpaque(false);
        detectedBox.add(detectedRepoLabel);
        detectedBox.add(redetectLink);

        JBLabel hint = new JBLabel("<html>仓库根目录、基线分支、远程名称会从当前项目自动检测，无需手动填写。<br>"
                + "目标分支固定为 uat-master（基于基线分支重建的集成分支），功能分支不可作为目标。<br>"
                + "目标分支允许尚不存在：勾选分支后应用，插件会从基线分支自动创建并推送。<br>"
                + "分支集合保存在 .git/branchcomposer-set，重建队列保存在 .git/branchcomposer-rebuild；"
                + "重建前的目标分支会自动备份到 refs/branchcomposer/backup。<br>"
                + "已自动开启 git rerere（rerere.enabled / rerere.autoupdate），"
                + "冲突解决结果会记录在 .git/rr-cache，重建时自动复用，不会反复让你解决同一个冲突。</html>");
        hint.setForeground(JBColor.namedColor("Label.infoForeground", 0x7A7A7A));

        JPanel form = FormBuilder.createFormBuilder()
                .addLabeledComponent(new JBLabel("检测到的仓库"), detectedBox)
                .addLabeledComponent(new JBLabel("仓库根目录"), repoPathField)
                .addLabeledComponent(new JBLabel("基线分支"), baseBranchField)
                .addLabeledComponent(new JBLabel("目标分支"), targetBranchField)
                .addLabeledComponent(new JBLabel("远程名称"), remoteField)
                .addVerticalGap(8)
                .addComponent(saveButton)
                .addVerticalGap(12)
                .addComponent(hint)
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();
        form.setBorder(JBUI.Borders.empty(12));

        add(form, BorderLayout.NORTH);
    }

    private void detectAndFill() {
        File root = service.repoRoot();
        if (root == null || !new File(root, ".git").exists()) {
            detectedRepoLabel.setText("未检测到 Git 仓库，请手动填写仓库根目录");
            return;
        }
        detectedRepoLabel.setText(root.getAbsolutePath());
        if (isEmpty(repoPathField.getText())) {
            repoPathField.setText(root.getAbsolutePath());
        }

        GitExecutor git = new GitExecutor(root);
        String remote = detectRemote(git);
        if (!remote.isEmpty() && isEmpty(remoteField.getText())) {
            remoteField.setText(remote);
        }
        String effectiveRemote = remote.isEmpty()
                ? (isEmpty(remoteField.getText()) ? "origin" : remoteField.getText().trim())
                : remote;
        String base = detectBase(git, effectiveRemote);
        if (!base.isEmpty() && isEmpty(baseBranchField.getText())) {
            baseBranchField.setText(base);
        }
    }

    private String detectRemote(GitExecutor git) {
        Result result = git.run("remote");
        if (!result.ok()) {
            return "";
        }
        for (String line : result.stdout.split("\n")) {
            String name = line.trim();
            if (!name.isEmpty()) {
                return name;
            }
        }
        return "";
    }

    private String detectBase(GitExecutor git, String remote) {
        Result head = git.run("symbolic-ref", "--short", "refs/remotes/" + remote + "/HEAD");
        if (head.ok()) {
            String ref = head.stdout.trim();
            if (ref.startsWith(remote + "/")) {
                return ref.substring(remote.length() + 1);
            }
        }
        for (String candidate : new String[]{"master", "main", "develop"}) {
            if (git.run("rev-parse", "--verify", remote + "/" + candidate).ok()) {
                return candidate;
            }
        }
        return "";
    }

    private static boolean isEmpty(String value) {
        return value == null || value.trim().isEmpty();
    }

    private void loadFromState() {
        BranchComposerSettings.State state = BranchComposerSettings.getInstance(project).getState();
        repoPathField.setText(state.repoPath);
        baseBranchField.setText(state.baseBranch);
        targetBranchField.setText(state.targetBranch);
        remoteField.setText(state.remote);
    }

    private void save() {
        String repoPath = isEmpty(repoPathField.getText()) ? "" : repoPathField.getText().trim();
        String base = isEmpty(baseBranchField.getText()) ? "" : baseBranchField.getText().trim();
        String target = isEmpty(targetBranchField.getText()) ? "" : targetBranchField.getText().trim();
        String remote = isEmpty(remoteField.getText()) ? "" : remoteField.getText().trim();

        if (base.isEmpty() || target.isEmpty() || remote.isEmpty()) {
            Messages.showWarningDialog(project, "基线分支、目标分支、远程名称都不能为空。", "Branch Composer");
            return;
        }
        if (!BranchComposerService.REQUIRED_TARGET.equals(target)) {
            Messages.showWarningDialog(project,
                    "目标分支必须是 " + BranchComposerService.REQUIRED_TARGET + "（当前填写：" + target + "）。\n"
                            + "本插件基于基线分支重建该集成分支，功能分支不能作为目标，否则会误把功能分支当成 uat-master 重建。",
                    "Branch Composer");
            return;
        }
        if (!repoPath.isEmpty() && !new File(repoPath, ".git").exists()) {
            Messages.showWarningDialog(project, "路径 " + repoPath + " 不是一个 Git 仓库根目录。", "Branch Composer");
            return;
        }

        BranchComposerSettings.State state = BranchComposerSettings.getInstance(project).getState();
        state.repoPath = repoPath;
        state.baseBranch = base;
        state.targetBranch = target;
        state.remote = remote;

        Messages.showInfoMessage(project, "配置已保存。", "Branch Composer");
        if (onSaved != null) {
            onSaved.run();
        }
    }
}