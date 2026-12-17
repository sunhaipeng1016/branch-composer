package com.github.sunhaipeng1016.branchcomposer.plugin;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.tabs.JBTabs;
import com.intellij.ui.tabs.JBTabsFactory;
import com.intellij.ui.tabs.TabInfo;
import com.intellij.ui.tabs.TabsListener;
import com.github.sunhaipeng1016.branchcomposer.plugin.ui.AuditPanel;
import com.github.sunhaipeng1016.branchcomposer.plugin.ui.BranchListPanel;
import com.github.sunhaipeng1016.branchcomposer.plugin.ui.SettingsPanel;
import com.github.sunhaipeng1016.branchcomposer.plugin.ui.TaskPanel;
import org.jetbrains.annotations.NotNull;

import javax.swing.JComponent;

public class BranchComposerToolWindowFactory implements ToolWindowFactory {

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        BranchComposerService service = project.getService(BranchComposerService.class);

        BranchListPanel branchListPanel = new BranchListPanel(project, service);
        TaskPanel taskPanel = new TaskPanel(project, service);
        AuditPanel auditPanel = new AuditPanel(project, service);
        SettingsPanel settingsPanel = new SettingsPanel(project, service, () -> {
            branchListPanel.refresh();
            taskPanel.refresh();
            auditPanel.refresh();
        });

        JBTabs tabs = JBTabsFactory.createTabs(project, project);
        TabInfo branchTab = addTab(tabs, "合入清单", branchListPanel);
        addTab(tabs, "合并历史", taskPanel);
        addTab(tabs, "提交记录", auditPanel);
        addTab(tabs, "设置", settingsPanel);
        tabs.select(branchTab, false);
        tabs.addListener(new TabsListener() {
            @Override
            public void selectionChanged(TabInfo oldSelection, TabInfo newSelection) {
                if (newSelection == null) {
                    return;
                }
                JComponent component = newSelection.getComponent();
                if (component instanceof TaskPanel) {
                    ((TaskPanel) component).refresh();
                } else if (component instanceof AuditPanel) {
                    ((AuditPanel) component).refresh();
                }
            }
        });

        Content content = ContentFactory.getInstance()
                .createContent(tabs.getComponent(), "Branch Composer", false);
        toolWindow.getContentManager().addContent(content);
    }

    private static TabInfo addTab(JBTabs tabs, String title, JComponent component) {
        TabInfo tab = new TabInfo(component);
        tab.setText(title);
        tabs.addTab(tab);
        return tab;
    }
}