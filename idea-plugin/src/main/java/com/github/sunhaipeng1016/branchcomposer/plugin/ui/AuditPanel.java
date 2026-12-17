package com.github.sunhaipeng1016.branchcomposer.plugin.ui;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionPlaces;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.table.TableView;
import com.intellij.util.ui.ColumnInfo;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.ListTableModel;
import com.github.sunhaipeng1016.branchcomposer.plugin.BranchComposerService;
import com.github.sunhaipeng1016.branchcomposer.plugin.model.LogEntry;
import org.jetbrains.annotations.NotNull;

import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.table.TableCellRenderer;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.List;

public class AuditPanel extends JPanel {

    private static final String EMPTY_TEXT = "暂无提交记录";

    private final BranchComposerService service;
    private final ListTableModel<LogEntry> model = new ListTableModel<>(columns());
    private final TableView<LogEntry> table = new TableView<>(model);
    private final JBLabel statusLabel = new JBLabel(EMPTY_TEXT);
    private final AnAction refreshAction =
            new AnAction("刷新", "重新读取提交记录", AllIcons.Actions.Refresh) {
                @Override
                public void actionPerformed(@NotNull AnActionEvent event) {
                    refresh();
                }

                @Override
                public @NotNull ActionUpdateThread getActionUpdateThread() {
                    return ActionUpdateThread.EDT;
                }
            };

    private boolean refreshing;

    public AuditPanel(Project project, BranchComposerService service) {
        super(new BorderLayout(0, 4));
        this.service = service;
        setBorder(JBUI.Borders.empty(6, 8));

        DefaultActionGroup group = new DefaultActionGroup(refreshAction);
        ActionToolbar toolbar = ActionManager.getInstance()
                .createActionToolbar(ActionPlaces.TOOLWINDOW_CONTENT, group, true);
        toolbar.setTargetComponent(this);

        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(false);
        top.add(toolbar.getComponent(), BorderLayout.WEST);
        top.add(statusLabel, BorderLayout.EAST);

        configureTable();

        add(top, BorderLayout.NORTH);
        add(new JBScrollPane(table), BorderLayout.CENTER);
        refresh();
    }

    private static ColumnInfo<LogEntry, ?>[] columns() {
        return new ColumnInfo[]{
                new ColumnInfo<LogEntry, String>("提交") {
                    @Override
                    public String valueOf(LogEntry entry) {
                        return entry.sha;
                    }

                    @Override
                    public int getWidth(JTable table) {
                        return JBUI.scale(90);
                    }
                },
                new ColumnInfo<LogEntry, String>("作者") {
                    @Override
                    public String valueOf(LogEntry entry) {
                        return entry.author;
                    }

                    @Override
                    public int getWidth(JTable table) {
                        return JBUI.scale(110);
                    }
                },
                new ColumnInfo<LogEntry, String>("时间") {
                    @Override
                    public String valueOf(LogEntry entry) {
                        return entry.time;
                    }

                    @Override
                    public int getWidth(JTable table) {
                        return JBUI.scale(140);
                    }
                },
                new ColumnInfo<LogEntry, String>("说明") {
                    @Override
                    public String valueOf(LogEntry entry) {
                        return entry.subject;
                    }
                }
        };
    }

    private void configureTable() {
        table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, 0));
        table.setStriped(true);
        table.setRowHeight(JBUI.scale(26));
        table.setFillsViewportHeight(true);
        table.getTableHeader().setReorderingAllowed(false);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        TableCellRenderer defaultRenderer = table.getDefaultRenderer(Object.class);
        table.setDefaultRenderer(Object.class, (t, value, isSelected, hasFocus, row, column) -> {
            Component c = defaultRenderer.getTableCellRendererComponent(t, value, isSelected, hasFocus, row, column);
            if (c instanceof javax.swing.JComponent) {
                String text = value == null ? "" : value.toString();
                ((javax.swing.JComponent) c).setToolTipText(text.isEmpty() ? null : text);
            }
            return c;
        });
    }

    public void refresh() {
        if (refreshing) {
            return;
        }
        refreshing = true;
        table.setPaintBusy(true);
        statusLabel.setForeground(JBColor.namedColor("Label.infoForeground", 0x7A7A7A));
        statusLabel.setText("正在读取提交记录…");
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            List<LogEntry> entries = service.commitLog(200);
            List<LogEntry> result = new ArrayList<>(entries);
            ApplicationManager.getApplication().invokeLater(() -> {
                refreshing = false;
                table.setPaintBusy(false);
                model.setItems(result);
                statusLabel.setText(result.isEmpty() ? EMPTY_TEXT : "最近 " + result.size() + " 条提交");
            });
        });
    }
}