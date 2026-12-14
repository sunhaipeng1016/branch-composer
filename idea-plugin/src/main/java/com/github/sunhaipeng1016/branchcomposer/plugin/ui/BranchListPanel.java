package com.github.sunhaipeng1016.branchcomposer.plugin.ui;

import com.intellij.icons.AllIcons;
import com.intellij.notification.NotificationGroup;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionPlaces;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.ComboBox;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Disposer;
import com.intellij.ui.HyperlinkLabel;
import com.intellij.ui.JBColor;
import com.intellij.ui.SearchTextField;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.table.TableView;
import com.intellij.ui.BooleanTableCellEditor;
import com.intellij.ui.BooleanTableCellRenderer;
import com.intellij.util.ui.ColumnInfo;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.ListTableModel;
import com.intellij.util.ui.UIUtil;
import com.github.sunhaipeng1016.branchcomposer.plugin.BranchComposerService;
import com.github.sunhaipeng1016.branchcomposer.plugin.BranchComposerService.MergeResult;
import com.github.sunhaipeng1016.branchcomposer.plugin.BranchComposerService.Outcome;
import com.github.sunhaipeng1016.branchcomposer.plugin.BranchComposerService.Snapshot;
import com.github.sunhaipeng1016.branchcomposer.plugin.NativeConflictOpener;
import com.github.sunhaipeng1016.branchcomposer.plugin.model.BranchInfo;
import com.github.sunhaipeng1016.branchcomposer.plugin.model.BranchState;
import git4idea.repo.GitRepository;
import org.jetbrains.annotations.NotNull;

import javax.swing.Icon;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.event.ActionListener;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class BranchListPanel extends JPanel {

    private static final String FILTER_ALL = "全部分支";
    private static final String FILTER_SELECTED = "已纳入";
    private static final String FILTER_UNSELECTED = "未纳入";

    private static final Color SELECTED_COLOR = JBColor.namedColor("BranchComposer.selectedForeground", 0x2E7D32);
    private static final Color MUTED_COLOR = JBColor.namedColor("Label.infoForeground", 0x7A7A7A);
    private static final Color ERROR_COLOR = JBColor.namedColor("Label.errorForeground", 0xC0392B);

    private final Project project;
    private final BranchComposerService service;

    private final Set<String> pending = new LinkedHashSet<>();
    private final Set<String> stored = new LinkedHashSet<>();

    private final ComboBox<String> filterBox =
            new ComboBox<>(new String[]{FILTER_ALL, FILTER_SELECTED, FILTER_UNSELECTED});
    private final SearchTextField searchField = new SearchTextField();
    private final JBLabel titleLabel = new JBLabel();
    private final JBLabel summaryLabel = new JBLabel();
    private final JBLabel statusLabel = new JBLabel();
    private final HyperlinkLabel conflictLink = new HyperlinkLabel("查看冲突");
    private final ActionLink applyLink =
            new ActionLink("应用并重建", (ActionListener) event -> applyPending());

    private final ListTableModel<Row> model = new ListTableModel<>(createColumns());
    private final TableView<Row> table = new TableView<>(model);

    private final AnAction refreshAction =
            action("刷新", "重新读取分支与纳入状态", AllIcons.Actions.Refresh, this::refresh);
    private final AnAction rebuildAction =
            action("重建", "以最新基线分支重建目标分支并推送", AllIcons.Actions.Redo, this::rebuildTarget);
    private final AnAction finishAction =
            action("提交并推送", "提交已解决的冲突并推送集成分支", AllIcons.Actions.Upload, this::finishAndPush);

    private List<Row> allRows = new ArrayList<>();
    private Snapshot snapshot;
    private boolean refreshing;
    private volatile boolean operating;
    private final Timer refreshDebounce = new Timer(800, event -> refresh());
    private final ScheduledExecutorService autoContinueExecutor =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "BranchComposer-auto-continue");
                thread.setDaemon(true);
                return thread;
            });
    private volatile boolean autoContinuePending;
    private volatile String conflictHead;

    public BranchListPanel(Project project, BranchComposerService service) {
        super(new BorderLayout(0, 4));
        this.project = project;
        this.service = service;
        refreshDebounce.setRepeats(false);
        autoContinueExecutor.scheduleWithFixedDelay(this::pollConflict, 2000, 2000, TimeUnit.MILLISECONDS);
        Disposer.register(project, () -> autoContinueExecutor.shutdownNow());
        buildUi();
        project.getMessageBus().connect(project)
                .subscribe(GitRepository.GIT_REPO_CHANGE, repository -> refreshDebounce.restart());
        refresh();
    }

    private ColumnInfo<Row, ?>[] createColumns() {
        return new ColumnInfo[]{
                new ColumnInfo<Row, Boolean>("纳入") {
                    @Override
                    public Boolean valueOf(Row row) {
                        if (row.info.state == BranchState.BASELINE) {
                            return null;
                        }
                        return pending.contains(row.info.name);
                    }

                    @Override
                    public Class<?> getColumnClass() {
                        return Boolean.class;
                    }

                    @Override
                    public boolean isCellEditable(Row row) {
                        return row.info.state != BranchState.BASELINE && !operating && !refreshing;
                    }

                    @Override
                    public void setValue(Row row, Boolean value) {
                        if (row.info.state == BranchState.BASELINE) {
                            return;
                        }
                        if (Boolean.TRUE.equals(value)) {
                            pending.add(row.info.name);
                        } else {
                            pending.remove(row.info.name);
                        }
                        afterPendingChange();
                    }

                    @Override
                    public int getWidth(JTable table) {
                        return JBUI.scale(46);
                    }
                },
                new ColumnInfo<Row, String>("分支") {
                    @Override
                    public String valueOf(Row row) {
                        return row.info.name;
                    }

                    @Override
                    public int getWidth(JTable table) {
                        return JBUI.scale(190);
                    }
                },
                new ColumnInfo<Row, String>("状态") {
                    @Override
                    public String valueOf(Row row) {
                        return stateText(row.info.state);
                    }

                    @Override
                    public int getWidth(JTable table) {
                        return JBUI.scale(70);
                    }
                },
                new ColumnInfo<Row, String>("最近提交") {
                    @Override
                    public String valueOf(Row row) {
                        return row.info.commitTime;
                    }
                }
        };
    }

    private static String stateText(BranchState state) {
        if (state == BranchState.BASELINE) {
            return "基线";
        }
        if (state == BranchState.MERGED) {
            return "已纳入";
        }
        return "未纳入";
    }

    private static AnAction action(String text, String description, Icon icon, Runnable runnable) {
        return new AnAction(text, description, icon) {
            @Override
            public void actionPerformed(@NotNull AnActionEvent event) {
                runnable.run();
            }

            @Override
            public @NotNull ActionUpdateThread getActionUpdateThread() {
                return ActionUpdateThread.EDT;
            }
        };
    }

    private void buildUi() {
        setBorder(JBUI.Borders.empty(6, 8));

        titleLabel.setFont(UIUtil.getLabelFont().deriveFont(Font.BOLD));
        titleLabel.setText(targetName());
        summaryLabel.setForeground(MUTED_COLOR);
        summaryLabel.setText("正在读取…");

        JPanel titleBox = new JPanel(new BorderLayout(0, 2));
        titleBox.setOpaque(false);
        titleBox.add(titleLabel, BorderLayout.NORTH);
        titleBox.add(summaryLabel, BorderLayout.SOUTH);

        applyLink.setAutoHideOnDisable(true);
        applyLink.setEnabled(false);

        DefaultActionGroup group = new DefaultActionGroup();
        group.add(refreshAction);
        group.add(rebuildAction);
        group.add(finishAction);
        ActionToolbar toolbar = ActionManager.getInstance()
                .createActionToolbar(ActionPlaces.TOOLWINDOW_CONTENT, group, true);
        toolbar.setTargetComponent(this);

        JPanel headerRight = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        headerRight.setOpaque(false);
        headerRight.add(applyLink);
        headerRight.add(toolbar.getComponent());

        JPanel header = new JPanel(new BorderLayout(8, 0));
        header.setOpaque(false);
        header.add(titleBox, BorderLayout.CENTER);
        header.add(headerRight, BorderLayout.EAST);

        searchField.getTextEditor().getEmptyText().setText("搜索分支名");
        searchField.setPreferredSize(new Dimension(JBUI.scale(220), searchField.getPreferredSize().height));
        searchField.addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent event) {
                applyFilter();
            }

            @Override
            public void removeUpdate(DocumentEvent event) {
                applyFilter();
            }

            @Override
            public void changedUpdate(DocumentEvent event) {
                applyFilter();
            }
        });

        JPanel tools = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        tools.setOpaque(false);
        tools.add(new JBLabel("筛选"));
        tools.add(filterBox);
        tools.add(searchField);

        JPanel north = new JPanel(new BorderLayout(0, 4));
        north.setOpaque(false);
        north.add(header, BorderLayout.NORTH);
        north.add(tools, BorderLayout.SOUTH);

        statusLabel.setCopyable(true);
        conflictLink.setVisible(false);
        conflictLink.addHyperlinkListener(event -> NativeConflictOpener.open(project, true));

        JPanel status = new JPanel(new BorderLayout(8, 0));
        status.setOpaque(false);
        status.setBorder(JBUI.Borders.empty(2, 2, 0, 2));
        status.add(statusLabel, BorderLayout.CENTER);
        status.add(conflictLink, BorderLayout.EAST);

        configureTable();

        add(north, BorderLayout.NORTH);
        add(new JBScrollPane(table), BorderLayout.CENTER);
        add(status, BorderLayout.SOUTH);

        filterBox.addActionListener(event -> applyFilter());
    }

    private void configureTable() {
        table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, 0));
        table.setStriped(true);
        table.setRowHeight(JBUI.scale(26));
        table.setFillsViewportHeight(true);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getTableHeader().setReorderingAllowed(false);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        table.getEmptyText().setText("没有可显示的分支");

        table.getColumnModel().getColumn(0).setCellRenderer(new BooleanTableCellRenderer());
        table.getColumnModel().getColumn(0).setCellEditor(new BooleanTableCellEditor());
        table.getColumnModel().getColumn(0).setMaxWidth(JBUI.scale(46));
        table.getColumnModel().getColumn(1).setCellRenderer(new BranchRenderer());
        table.getColumnModel().getColumn(2).setCellRenderer(new StateRenderer());

        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent event) {
                if (!SwingUtilities.isLeftMouseButton(event) || event.getClickCount() != 2) {
                    return;
                }
                Row row = rowAt(event);
                if (row != null) {
                    toggle(row.info.name);
                }
            }

            @Override
            public void mousePressed(MouseEvent event) {
                maybeShowPopup(event);
            }

            @Override
            public void mouseReleased(MouseEvent event) {
                maybeShowPopup(event);
            }
        });
    }

    private Row rowAt(MouseEvent event) {
        int viewRow = table.rowAtPoint(event.getPoint());
        if (viewRow < 0) {
            return null;
        }
        return model.getItem(table.convertRowIndexToModel(viewRow));
    }

    private void maybeShowPopup(MouseEvent event) {
        if (!event.isPopupTrigger()) {
            return;
        }
        int viewRow = table.rowAtPoint(event.getPoint());
        if (viewRow >= 0) {
            table.setRowSelectionInterval(viewRow, viewRow);
        }
        JPopupMenu popup = new JPopupMenu();
        Row row = table.getSelectedObject();
        if (row != null) {
            boolean checked = pending.contains(row.info.name);
            JMenuItem toggleItem = new JMenuItem(
                    checked ? "取消勾选 " + row.info.name : "勾选 " + row.info.name,
                    checked ? AllIcons.General.Remove : AllIcons.General.Add);
            toggleItem.addActionListener(click -> toggle(row.info.name));
            popup.add(toggleItem);
            popup.addSeparator();
        }
        JMenuItem selectAllItem = new JMenuItem("全选（当前列表）", AllIcons.General.Add);
        selectAllItem.addActionListener(click -> {
            for (Row item : model.getItems()) {
                pending.add(item.info.name);
            }
            afterPendingChange();
        });
        JMenuItem clearAllItem = new JMenuItem("全不选", AllIcons.General.Remove);
        clearAllItem.addActionListener(click -> {
            pending.clear();
            afterPendingChange();
        });
        JMenuItem resetItem = new JMenuItem("恢复为已保存的集合", AllIcons.Actions.Rollback);
        resetItem.addActionListener(click -> {
            pending.clear();
            pending.addAll(stored);
            afterPendingChange();
        });
        popup.add(selectAllItem);
        popup.add(clearAllItem);
        popup.add(resetItem);
        popup.addSeparator();
        JMenuItem applyItem = new JMenuItem("应用并重建 " + targetName(), AllIcons.Actions.Redo);
        applyItem.setEnabled(isDirty());
        applyItem.addActionListener(click -> applyPending());
        popup.add(applyItem);
        JMenuItem refreshItem = new JMenuItem("刷新", AllIcons.Actions.Refresh);
        refreshItem.addActionListener(click -> refresh());
        popup.add(refreshItem);
        popup.show(table, event.getX(), event.getY());
    }

    private void toggle(String name) {
        if (operating || refreshing) {
            return;
        }
        if (snapshot != null && name.equals(snapshot.baseBranch)) {
            return;
        }
        if (!pending.remove(name)) {
            pending.add(name);
        }
        afterPendingChange();
    }

    private void afterPendingChange() {
        SwingUtilities.invokeLater(() -> {
            model.fireTableDataChanged();
            updateSummary();
            String filter = (String) filterBox.getSelectedItem();
            if (!FILTER_ALL.equals(filter)) {
                applyFilter();
            }
            updateStatus();
        });
    }

    private boolean isDirty() {
        return snapshot != null && snapshot.error == null && !pending.equals(stored);
    }

    public void refresh() {
        if (!ApplicationManager.getApplication().isDispatchThread()) {
            ApplicationManager.getApplication().invokeLater(this::refresh);
            return;
        }
        if (refreshing || operating) {
            return;
        }
        refreshing = true;
        table.setPaintBusy(true);
        statusLabel.setForeground(MUTED_COLOR);
        statusLabel.setText("正在读取 git 状态…");
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            Snapshot loaded;
            try {
                loaded = service.load();
            } catch (Exception ex) {
                loaded = new Snapshot();
                loaded.error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            }
            Snapshot result = loaded;
            ApplicationManager.getApplication().invokeLater(() -> {
                refreshing = false;
                table.setPaintBusy(false);
                applySnapshot(result);
            });
        });
    }

    private void applySnapshot(Snapshot loaded) {
        boolean hadEdits = isDirty();
        Set<String> edits = new LinkedHashSet<>(pending);
        this.snapshot = loaded;
        allRows = new ArrayList<>();
        stored.clear();
        stored.addAll(loaded.targetBranches);

        if (loaded.error != null) {
            pending.clear();
            model.setItems(new ArrayList<>());
            table.getEmptyText().setText("没有可显示的分支");
            statusLabel.setForeground(ERROR_COLOR);
            statusLabel.setText(loaded.error);
            statusLabel.setToolTipText(loaded.error);
            conflictLink.setVisible(false);
            titleLabel.setText(targetName());
            summaryLabel.setText("");
            applyLink.setEnabled(false);
            return;
        }

        Set<String> names = new LinkedHashSet<>();
        for (BranchInfo info : loaded.branches) {
            allRows.add(new Row(info));
            names.add(info.name);
        }
        stored.remove(loaded.baseBranch);
        pending.clear();
        if (hadEdits) {
            pending.addAll(edits);
            pending.retainAll(names);
        } else {
            pending.addAll(stored);
        }
        pending.remove(loaded.baseBranch);
        table.getEmptyText().setText("没有可显示的分支");
        applyFilter();
        updateSummary();
        updateStatus();
        statusLabel.setToolTipText("仓库 " + loaded.repoRoot + "    当前分支 " + loaded.currentBranch);
    }

    private void updateSummary() {
        titleLabel.setText(targetName());
        if (snapshot == null) {
            summaryLabel.setText("正在读取…");
            applyLink.setEnabled(false);
            return;
        }
        if (snapshot.error != null) {
            summaryLabel.setText("");
            applyLink.setEnabled(false);
            return;
        }
        StringBuilder text = new StringBuilder();
        if (snapshot.targetExists) {
            text.append("以 ").append(snapshot.baseBranch).append(" 为基准，已勾选 ")
                    .append(pending.size()).append(" 个分支");
        } else {
            text.append("远程暂无 ").append(targetName()).append("，应用后将从 ")
                    .append(snapshot.baseBranch).append(" 自动创建，已勾选 ")
                    .append(pending.size()).append(" 个分支");
        }
        if (isDirty()) {
            text.append("  ·  有改动待应用");
        }
        if (snapshot.baseAhead > 0) {
            text.append("  ·  ").append(snapshot.baseBranch).append(" 有 ")
                    .append(snapshot.baseAhead).append(" 个新提交待重建");
        }
        if (snapshot.fetchFailed) {
            text.append("  ·  拉取远端失败，列表可能不是最新");
        }
        summaryLabel.setText(text.toString());
        applyLink.setEnabled(isDirty() && !operating && !refreshing);
    }

    private void updateStatus() {
        if (snapshot == null) {
            return;
        }
        conflictLink.setVisible(snapshot.merging);
        statusLabel.setForeground(MUTED_COLOR);
        if (snapshot.error != null) {
            statusLabel.setForeground(ERROR_COLOR);
            statusLabel.setText(snapshot.error);
            return;
        }
        String hint;
        if (snapshot.merging) {
            hint = "有未完成的重建/合并，解决冲突后会自动提交并继续推送。";
        } else if (snapshot.baseAhead > 0) {
            hint = snapshot.baseBranch + " 有 " + snapshot.baseAhead
                    + " 个新提交尚未进入 " + targetName() + "，点「重建」更新。";
        } else if (isDirty()) {
            hint = "勾选已修改，点「应用并重建」生效。";
        } else {
            hint = "勾选要纳入的分支，然后点「应用并重建」；重建结果会自动强制推送。";
        }
        statusLabel.setText(hint);
    }

    private void applyFilter() {
        String filter = (String) filterBox.getSelectedItem();
        String keyword = searchField.getText() == null ? "" : searchField.getText().trim().toLowerCase();
        List<Row> filtered = new ArrayList<>();
        for (Row row : allRows) {
            boolean checked = pending.contains(row.info.name);
            if (row.info.state == BranchState.BASELINE && !FILTER_ALL.equals(filter)) {
                continue;
            }
            if (FILTER_SELECTED.equals(filter) && !checked) {
                continue;
            }
            if (FILTER_UNSELECTED.equals(filter) && checked) {
                continue;
            }
            if (!keyword.isEmpty() && !row.info.name.toLowerCase().contains(keyword)) {
                continue;
            }
            filtered.add(row);
        }
        model.setItems(filtered);
    }

    private void applyPending() {
        if (operating || refreshing || snapshot == null || snapshot.error != null || !isDirty()) {
            return;
        }
        Set<String> desired = new LinkedHashSet<>(pending);
        String target = targetName();
        int added = 0;
        for (String name : desired) {
            if (!stored.contains(name)) {
                added++;
            }
        }
        int removed = 0;
        for (String name : stored) {
            if (!desired.contains(name)) {
                removed++;
            }
        }
        StringBuilder message = new StringBuilder();
        message.append("合入 ").append(added).append(" 个、移除 ").append(removed)
                .append(" 个分支，然后强制推送 ").append(target).append("。");
        if (!snapshot.targetExists) {
            message.append("\n远程暂无 ").append(target).append("，将从 ")
                    .append(snapshot.baseBranch).append(" 自动创建。");
        }
        message.append("\n冲突时会打开 IDEA 原生合并界面，解决后自动继续推送。\n\n确定执行吗？");
        if (!confirm(message.toString(), "重建 " + target, "重建并推送", false)) {
            return;
        }
        runAsync("正在重建 " + target + " ...", () -> service.applySet(desired));
    }

    private boolean confirm(String message, String title, String yesText, boolean warning) {
        Icon icon = warning ? Messages.getWarningIcon() : Messages.getQuestionIcon();
        return Messages.showYesNoDialog(project, message, title, yesText, "取消", icon) == Messages.YES;
    }

    private void finishAndPush() {
        runAsync("正在提交并推送 ...", service::finishAndPush);
    }

    private void rebuildTarget() {
        if (operating || refreshing || snapshot == null || snapshot.error != null) {
            return;
        }
        if (snapshot.merging) {
            NotificationGroupManager.getInstance().getNotificationGroup("Branch Composer")
                    .createNotification("请先处理冲突", "当前有未完成的重建/合并，请先解决冲突。",
                            NotificationType.WARNING)
                    .notify(project);
            return;
        }
        StringBuilder message = new StringBuilder();
        message.append("以最新 ").append(snapshot.baseBranch).append(" 重建 ")
                .append(targetName()).append("（").append(stored.size()).append(" 个分支");
        if (snapshot.baseAhead > 0) {
            message.append(" + ").append(snapshot.baseAhead).append(" 个新提交");
        }
        message.append("），并强制推送。\n\n确定执行吗？");
        if (!confirm(message.toString(), "重建 " + targetName(), "重建并推送", false)) {
            return;
        }
        runAsync("正在重建 " + targetName() + " ...", service::rebuild);
    }

    private void startAutoContinue() {
        autoContinuePending = true;
        conflictHead = null;
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            String head = service.headSha();
            if (autoContinuePending && conflictHead == null) {
                conflictHead = head;
            }
        });
    }

    private void stopAutoContinue() {
        autoContinuePending = false;
        conflictHead = null;
    }

    private void pollConflict() {
        if (!autoContinuePending || operating || conflictHead == null) {
            return;
        }
        String head = conflictHead;
        int progress;
        try {
            progress = service.conflictProgress(head);
        } catch (Exception ex) {
            return;
        }
        if (progress == BranchComposerService.CONFLICT_WAITING) {
            return;
        }
        autoContinuePending = false;
        if (progress == BranchComposerService.CONFLICT_GONE) {
            ApplicationManager.getApplication().invokeLater(this::refresh);
            return;
        }
        continueInBackground();
    }

    private void continueInBackground() {
        if (operating) {
            autoContinuePending = true;
            return;
        }
        operating = true;
        ApplicationManager.getApplication().invokeLater(() -> {
            statusLabel.setForeground(MUTED_COLOR);
            statusLabel.setText("冲突已解决，正在自动提交并继续推送…");
            table.setPaintBusy(true);
        });
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            MergeResult result;
            try {
                result = service.finishAndPush();
            } catch (Exception ex) {
                result = new MergeResult(Outcome.FAILED,
                        ex.getMessage() == null ? ex.toString() : ex.getMessage());
            }
            MergeResult finalResult = result;
            ApplicationManager.getApplication().invokeLater(() -> {
                operating = false;
                table.setPaintBusy(false);
                afterResult(finalResult);
            });
        });
    }

    private void runAsync(String status, Action action) {
        if (operating) {
            NotificationGroupManager.getInstance().getNotificationGroup("Branch Composer")
                    .createNotification("请稍候", "上一个操作仍在执行中。", NotificationType.WARNING)
                    .notify(project);
            return;
        }
        operating = true;
        statusLabel.setForeground(MUTED_COLOR);
        statusLabel.setText(status);
        table.setPaintBusy(true);
        updateSummary();
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            MergeResult result;
            try {
                result = action.run();
            } catch (Exception ex) {
                result = new MergeResult(Outcome.FAILED,
                        ex.getMessage() == null ? ex.toString() : ex.getMessage());
            }
            MergeResult finalResult = result;
            ApplicationManager.getApplication().invokeLater(() -> {
                operating = false;
                table.setPaintBusy(false);
                afterResult(finalResult);
            });
        });
    }

    private void afterResult(MergeResult result) {
        refresh();
        NotificationGroup group = NotificationGroupManager.getInstance().getNotificationGroup("Branch Composer");
        if (result.outcome == Outcome.CONFLICT) {
            group.createNotification("存在冲突", result.message, NotificationType.WARNING)
                    .addAction(action("打开冲突界面", "打开 IDEA 原生冲突解决界面",
                            AllIcons.General.Information, () -> NativeConflictOpener.open(project, true)))
                    .notify(project);
            NativeConflictOpener.open(project, true);
            startAutoContinue();
            return;
        }
        stopAutoContinue();
        if (result.outcome == Outcome.FAILED) {
            group.createNotification("操作失败", result.message, NotificationType.ERROR).notify(project);
            return;
        }
        group.createNotification("操作完成", result.message, NotificationType.INFORMATION).notify(project);
    }

    private String targetName() {
        return snapshot == null || snapshot.targetBranch.isEmpty() ? "uat-master" : snapshot.targetBranch;
    }

    private interface Action {
        MergeResult run();
    }

    private static final class StateRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                       boolean hasFocus, int row, int column) {
            Component component = super.getTableCellRendererComponent(
                    table, value, isSelected, hasFocus, row, column);
            String text = value == null ? "" : value.toString();
            if (!isSelected) {
                if ("已纳入".equals(text) || "基线".equals(text)) {
                    component.setForeground(SELECTED_COLOR);
                } else {
                    component.setForeground(MUTED_COLOR);
                }
            }
            return component;
        }
    }

    private static final class BranchRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                       boolean hasFocus, int row, int column) {
            Component component = super.getTableCellRendererComponent(
                    table, value, isSelected, hasFocus, row, column);
            setToolTipText(value == null ? null : value.toString());
            return component;
        }
    }

    public static final class Row {
        public final BranchInfo info;

        public Row(BranchInfo info) {
            this.info = info;
        }

        @Override
        public String toString() {
            return info.name;
        }
    }
}