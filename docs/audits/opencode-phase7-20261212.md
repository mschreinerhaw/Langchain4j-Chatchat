# OpenCode 第七阶段验收

以 `3b2f1bd63135da3b2c445577eaf3ac6736581a08` 为整改基线，继承第六阶段成果收尾提交。当前候选 `a5ba3419dce39687441b540f84d847cde0386f75` 已从可追溯的 Git 源码包构建并部署到独立候选。API 镜像摘要 `sha256:04d0ccf6c29f9ed7fd03e728e8202eb8999be204b2d364f85de5e27492a3b95c`。Broker、Executor、OpenCode 2.5.1 Worker 和 Web 产物沿用上一候选。生产 18100 保持镜像 `sha256:ce44228cfc5da5add0a3057aa54e37aa869e56a63fcfa5f1e8e12756dcaa4bc7` 和 Shell 禁用策略。受控证据在 `/mnt/disk01/opencode-p0-candidate.SmolVNRR`。

## 成果显示、回读和幂等

列表按任务、运行、规范相对路径和 SHA-256 生成一个可见条目。同一路径的等字节阶段版本和正式副本同时存在时，正式副本优先。不同内容的阶段版本和已颁发给用户的原件下载入口继续有效。Markdown 和图表的阶段恢复可读取已经持久化的原件，即使停止后归档回执缺失。

在新候选分别对既有正常完成、超时、取消、Worker 异常退出和 Silo 恢复五项真实任务执行三次授权回读，全部保留原终态。验证工作区路径、文件字节和登记摘要，PNG 额外核验块 CRC 和图像数据，JSON 核验结构，Markdown 核验 3 行合计 549。五项任务均无新增文件登记和模型请求。证据 `phase7-artifact-readback.json` SHA-256 为 `b2e071a19313546d01ea677a639bc26f619034aed6996e4e85f89fc3446ebe52`。

对已经取消的任务 `native-15b562e7f4adcfc38b311c5697032a6a060f59338beca1e83eec534ada4baf7f` 再调用两次授权取消接口，均返回 HTTP 200。任务版本仍为 83，事件游标仍为 84，新增文件登记数为 0。受控回执 `phase7-repeat-cancel.json` SHA-256 为 `58876b2318c39ecd36db445ba0a255949bcdc6737e641872f26f4a14402c71de`。

在真实 Chromium 中刷新候选页面，使用同一认证会话再次读取成果接口，任务 `native-d9c90b14af8d6e83587d800f611b12135dab648bc8e28c4b9baac6bb8b30e5f2` 仍为 `COMPLETED`，事件游标 138 和三份下载的 ID、哈希均一致。证据 `phase7-browser-artifact-refresh.json` SHA-256 为 `48d867fd97ff512523dea216cf31f112fe93bbe7808ae530d15cad48d2c30d54`。该探针验证浏览器刷新和认证回读。原会话业务 UI 重建和唯一最终答复仍待完整验收。

在当前候选使用原始三行 CSV、原问题、原 `REPORT` 契约、`qwen3.8-27b` 和 180 秒预算重新执行。任务 `native-fba2ca40188878243d28da9c6b5c39a94d487470eb5d56b58837ace7c8f6e173` 在 116.39 秒正常完成，Markdown、PNG 和 JSON 均通过授权接口下载并对账。证据 `phase7-180-case-A.json` SHA-256 为 `7c8b06e4414bcd3adb8769780cd50870e35e814f5aaa72af77f0d7cd22c073f9`。第六阶段的短预算用例保留为参考证据。

同条件第二次运行任务 `native-2381649609efa87a724cd3c332a98df5571b72134fa6d7229b26078ae06f0026` 在 111.50 秒正常完成，三类产物均从授权接口下载，哈希一致。证据 `phase7-180-repeat-case-A.json` SHA-256 为 `70f46a22e9941b9f48cef2209dba85ee6316328dff5880369546abb75e8a7543`。两次真实任务均提前完成，第七阶段尚无该场景实际触达 180 秒的超时证据。

## 生产旧镜像回读

从已升级的候选数据库复制数据至独立 PostgreSQL 数据库 `phase7_rollback_a5ba3419`，使用生产 18100 当前实际镜像启动影子 API。探针沿用候选测试身份和候选 Silo，影子 Worker 控制面指向关闭的端口。候选数据库和生产数据库均未改为旧快照。

原会话读取返回 HTTP 200，五项任务状态均可查。以游标分页逐项读完 138、110、84、162、147 条事件，合计 641 条，序列与新候选一致。旧版正式交付入口拒绝了 10 项阶段原件。旧版已有的授权监控下载接口可以读取这些原件，SHA-256 匹配。兼容读取可沿用该入口，业务客户端需从旧版正式下载入口失败后转入该授权读取路径。暂未通过旧镜像回滚后重新提交兼容业务任务的验证。

受控回执 `authorized-readback.json` SHA-256 为 `683494b9d1abc78a10c56f6c7112b0d5dbf17c4b62457278cf24b53e39829f16`，游标和兼容下载回执 `cursor-and-artifact-compatibility.json` SHA-256 为 `96ecb4e48333beb167e5f5298e845be32a6dbeade9f11b522300beef6efe0ae4`。

## MCP、Shell 与原生状态恢复

- 资产确认提案失败后，Java 保留真实失败和已有授权目录回执，阻断依赖该资产的取数步骤。原执行范围内可独立执行的分支继续按原策略处理。这一类确认失败不会单独触发整张解释计划重跑。保留 `confirm_required`、模板和数据权限校验。Java 定向测试 48 项通过。
- 候选 MCP 库仍有 90 个 SQL 模板、0 个 SQL 数据源、0 个模板绑定，候选库没有数据库运维 Agent 发布。真实 InnoDB 需要通过正常发布流程接入 Agent 第 10 版、MCP 调用权限、`LiveData测试库_223` 只读连接及模板绑定、可用 Web 测试身份和真实审批人。未再次使用此前被拒绝的生产身份。
- Linux 4.18 下独立 OCI Shell 的原型证据保留。可信控制面、Shell 与 Worker 配额合并及实际生命周期回收尚未正式集成。
- 原有严格围栏和 SQLite 一致性备份仍用于同机恢复。工作区状态和数据库尚无可供异机读取的 Silo 原子恢复代次。单机删卷闭环、Silo 恢复与自动调度均未验收；跨物理主机验证还需要第二台实际 Worker。
- 监控现已能读取现有任务和原生 Session、工具事件、供应商用量和执行回执。本次未增加缺失的停止、围栏与归档分段计时。

## 发布结论

当前候选的完整门禁仍未通过。门禁核验脚本退出码 1，结果 `phase7-release-gate.json` SHA-256 为 `e8216443fa56ecea9e8127af2a91dfe6e5a74f77430bc16c84ade0748bd22d48`。真实 60 分钟任务缺少授权、具备足够工作量的业务输入和独立环境相关验收配置。部署回执 `phase7-deployment.json` SHA-256 为 `5e3ea66a3248f8ee03398c098feb25596787a11f9bb91d4a496c8cbb0c89d02d`。
