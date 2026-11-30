# 搜索焦点回归案例

修改普通源码的选区监听、编辑器头部，或升级 IntelliJ SDK 时，先核对本案例的实验条件，再运行对应回归。已验证环境为 Windows、GoLand 2026.2.2.1 / GO-262.10315.160；其他平台与 SDK 版本需要重新核验。

## 问题与有效证据

2026-11-17 用户报告：Ctrl+F 搜索后按 Enter，本应切到下一个匹配，却因暂存状态刷新失去查找框焦点，回车进入代码。匹配会改变源码选区，不能据此把搜索导航当作用户在代码中选择了暂存范围。

最初的 31 项检查只确认查询文字、焦点及源码内容仍在，没有断言匹配位置确实前进。向组件直接 `dispatchEvent()` 不能证明 IDE 快捷键处理链执行；最后主动请求源码焦点，也不能证明原生关闭搜索后自然恢复刷新。保存的文本框引用仍有文字，不代表它仍显示或属于有效搜索会话。

2026-11-23 加强后的修复前对照：连续 Enter 能前进，但“搜索栏仍开启、代码区获得焦点后刷新”的断言失败。最终修复通过 46 项源码集成检查，当次平台 ERROR／SEVERE 为 0；用户随后确认“测试已修复”。

本次证据对应 0.3.21 生产 JAR SHA-256 `7F5837E62DAC322AE64DA7F0B50EA4406AC0A82309451EC5BC0ACCC679990358`。当时修复前报告为 `build/find-session-before2-20261123/smoke-report.txt`，最终报告为 `build/find-session-final-20261123/smoke-report.txt`；这些是本地临时构建产物，可能被清理，长期复现以测试源码为入口。0.3.22 的版本变更用于后续更新诊断工具，不代表又对其执行了相同 IDE 集成检查。

## 会改变修复方案的认识

原生搜索会话与键盘焦点是两个状态。搜索栏仍开着时，代码区可以持有焦点；仅在焦点位于查找框时推迟刷新，会漏掉这个分支。

在该 SDK 中，`EditorSearchSession.get(editor)` 识别顶层原生搜索头部或其会话属性。把搜索头部放进普通容器后，界面看起来仍有搜索栏，原生 API 却可能找不到会话。因此当前实现推迟整个搜索会话期间的选区状态刷新，避免重新挂载搜索组件。

关闭搜索时还需覆盖“代码区已经持有焦点、没有 permanent header”的情形。该 SDK 清空最后一个 header 时不一定发出 `PROP_HEADER_COMPONENT`，也不一定再发生 `focusGained`。当前实现同时观察搜索组件移除，并在解绑／销毁时清理监听；具体机制以 [SourceStagingService](../src/main/java/io/github/youjiaxing/diffnav/SourceStagingService.java) 的 `deferRefresh`、`observeSearchHeader` 和 `resumeDeferred` 为准。

## 回归与重验入口

真实测试入口为 [SourceStagingChecks](../src/smoke/java/io/github/youjiaxing/diffnav/smoke/SourceStagingChecks.java)，由源码集成阶段执行：

1. 通过原生 Find action 打开搜索，等待输入框实际获得焦点、匹配结果计算完成及游标可用。
2. 把按下、输入、释放事件投递到 IDE 事件队列，使用实际焦点组件；连续 Enter 后断言游标与选区到达预期匹配，同时检查搜索会话、header 身份、可见性和源码内容。
3. 让代码区获得焦点，保持搜索开启，再触发暂存状态刷新和原生下一个匹配按钮，验证会话及导航仍有效。
4. 在代码区已有焦点、刷新已推迟且无 permanent header 的条件下关闭原生搜索；测试不额外刷新或改选，等待新的暂存计算完成。

可通过 [Node.js 回归入口](../scripts/run-source-marker-regression.mjs) 运行；参数见 `--help`。源码阶段隔离 IDE 配置及测试仓库。测试中的 `ActionButton.click()` 覆盖原生 action，不代表完整鼠标按下／释放链或物理键盘测试。

升级 SDK、改变 header 包装方式或调整搜索关闭监听时，重新检查上述 API 与事件行为，并用同一断言做修复前失败、修复后通过的对照。不要只以总通过项数、日志零错误或手动拉回焦点作为焦点问题的验收依据。
