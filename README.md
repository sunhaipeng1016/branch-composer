# Branch Composer

IntelliJ IDEA 插件：维护 `uat-master` 始终等于 `master + 有序合入清单的合并结果`。

## 核心概念

- **合入清单**：按目标分支维护的分支集合，保存在仓库的 `.git/branchcomposer-set`（每行 `目标分支<TAB>分支名`），是「哪些分支在 `uat-master` 上」的唯一事实来源；文件缺失时会从 `基线..目标` 的合并提交历史自动重放推断。
- **重建**：勾选变更不直接改 `uat-master`，而是先把本地目标分支 `reset --hard` 到最新 `master`，再按集合顺序逐个 `merge --no-ff` 并提交，最后 `push --force-with-lease`。
- **冲突闭环**：冲突时保留 Git 工作区与重建队列（`.git/branchcomposer-rebuild`），自动打开 IDEA 原生合并工具；解决完冲突后列表每 2 秒探测一次，检测到已解决即自动提交、继续剩余分支并推送（也可手动点「提交并推送」）。
- **自动复用冲突解决**：自动开启 git `rerere`（`rerere.enabled` / `rerere.autoupdate`），重建时复用历史冲突解决方案。
- **已删除分支重放**：退出或远端已删除的分支，其历史合并提交 SHA 记录在 `.git/branchcomposer-excluded`；需要恢复/重建时用 `cherry-pick -m 1` 重放这些合并提交，重建出等价的合并节点。
- **可回滚**：每次重建前把远端目标分支备份到 `refs/branchcomposer/backup/<目标分支>/<yyyyMMdd-HHmmss>`。

## 工程结构

```
branch-composer/
└── idea-plugin/            # IDEA 插件源码（Java 21）
    ├── src/main/java/com/github/sunhaipeng1016/branchcomposer/plugin/
    │   ├── BranchComposerService.java            # 清单读写、重建、推送、冲突续跑、日志查询
    │   ├── BranchComposerSettings.java           # 项目级持久化配置（branch-composer.xml）
    │   ├── BranchComposerToolWindowFactory.java  # 工具窗与 4 个 Tab
    │   ├── NativeConflictOpener.java          # 调用 IDEA 原生 GitConflictResolver
    │   ├── ShowConflictsAction.java           # Tools 菜单「解决冲突」入口
    │   ├── git/GitExecutor.java               # git 命令执行封装
    │   ├── model/                             # BranchInfo / BranchState / LogEntry
    │   └── ui/                                # BranchListPanel / TaskPanel / AuditPanel / SettingsPanel
    ├── src/main/resources/META-INF/plugin.xml
    └── build.sh                               # 直接用 IDEA 自带 JBR + 平台类库编译打包
```

## 功能

- **合入清单**（`BranchListPanel`）：勾选式分支表格（纳入 / 分支 / 状态 / 最近提交），勾选后点「应用并重建」一次性批量生效；支持「全部 / 已纳入 / 未纳入」筛选、分支名搜索、右键全选 / 全不选 / 恢复为已保存集合；顶部工具条提供「刷新 / 重建 / 提交并推送」。
- **状态判定**：以 `.git/branchcomposer-set` 与 `git branch -r --merged <目标分支>` 双来源判断，并可从合并提交历史重放已删除分支。
- **基线可见**：列表首行固定显示基线分支（如 `master`）及最近提交；基线有新提交时在摘要和状态栏提示，可一键「重建」把最新基线并入目标分支。
- **目标分支可缺失**：远端没有 `uat-master` 时也能正常使用，首次应用会从基线分支自动创建并推送，并建立本地跟踪分支。
- **远端新鲜度**：每次刷新先执行 `git fetch --prune`，拉取失败时在摘要中明确提示列表可能不是最新。
- **合并历史**（`TaskPanel`）：以 `--first-parent --merges` 列出目标分支最近 100 条合并提交。
- **提交记录**（`AuditPanel`）：列出目标分支最近 200 条提交。
- **冲突处理**：冲突时弹出通知并自动打开 IDEA 原生冲突解决界面；也可通过 Tools 菜单 `Branch Composer: 解决冲突` 手动打开。冲突解决后自动续跑。
- **设置**（`SettingsPanel`）：自动检测当前项目仓库根目录、远程名称、基线分支（优先读 `refs/remotes/<remote>/HEAD`，回退 `master` / `main` / `develop`），无需手填；可手动保存配置。

## 重建流程

1. `prepareTarget`：切到目标分支（不存在则基于远端目标或基线创建），`git fetch --prune`；若本地目标分支有未推送提交则拒绝执行，落后远端时用 `merge --ff-only` 快进。
2. 读取集合并校验远端分支是否存在；远端已删除的分支改用 `cherry-pick -m 1` 重放 `.git/branchcomposer-excluded` 中的合并提交。
3. 备份当前远端目标分支到 `refs/branchcomposer/backup`，开启 rerere，然后 `git reset --hard <remote>/<基线>`。
4. 按集合顺序逐个 `merge --no-ff --no-commit` 并 `commit --no-edit`；空合并自动 abort。
5. 全部完成后 `git push --force-with-lease <remote> <目标分支>`。
6. 中途冲突：当前项从队列移除、剩余项写入 `.git/branchcomposer-rebuild` 后返回冲突；解决后「提交并推送」从队列继续。

## 构建与安装

前置：macOS + IntelliJ IDEA（`build.sh` 从 `/Applications/IntelliJ IDEA.app/Contents` 取 JBR 与平台类库）。插件 `since-build=253`、`until-build=263.*`，适用于 IDEA 2025.3 ~ 2026.3；编译按 `--release 21` 输出，因此可同时跑在 2025.3（JBR 21）和 2026.x（JBR 25）上。

```bash
cd idea-plugin
bash build.sh              # 产物：build/branch-composer.jar
bash build.sh --install    # 同时复制到 IDEA 插件目录
```

`--install` 默认复制到 `~/Library/Application Support/JetBrains/IntelliJIdea2026.3/plugins/branch-composer/lib/branch-composer.jar`，其他 IDEA 版本请修改 `build.sh` 末尾的 `PLUGDIR`。

安装后重启 IDEA，在右侧工具窗打开 `Branch Composer`。

## 配置

工具窗「设置」页可配置仓库根目录、基线分支（默认 `master`）、目标分支（默认 `uat-master`）、远程名称（默认 `origin`），配置保存在项目级 `branch-composer.xml`；仓库、远程与基线会自动检测并回填，留空字段使用默认值。

## 使用前提

1. `uat-master` 建议设为受保护分支。
2. 当前账号需具备对 `uat-master` 的 push / force push 权限（重建使用 `push --force-with-lease`；若平台禁止，可走删除重建回退方案）。
3. 开发者不应直接 push `uat-master`。
4. 重建期间不要同时在 IDEA 里手动执行 merge / cherry-pick / revert，插件会在检测到未完成操作时拒绝执行。