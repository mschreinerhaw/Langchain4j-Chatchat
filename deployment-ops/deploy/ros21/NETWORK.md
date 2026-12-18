# ROS21 共享网络自动修复

适用于标准 ROS21 Linux Docker 单机部署，使用本机 Docker、Compose v2、systemd 和 Python 3.11。请在宿主机以 root 执行。独立源码部署拓扑不适用。

## 已部署站点

在维护窗口核对压缩包摘要，解压并进入目录。已有控制台时，先备份 /usr/local/lib/ros21-ops/ros21.py 和同名 systemd 单元。安装会更新该运维程序，保留现场 Compose、镜像和数据库。

```bash
sha256sum -c SHA256SUMS
python3 -I ros21.py network-check
sh install-network.sh
systemctl status ros21-network.timer
journalctl -u ros21-network.service -n 40 --no-pager
```

如果只读检查报告网络不一致，先暂停新任务并确认能排空在途任务。可在安装前运行 `python3 -I ros21.py network-repair`，随后重复检查。其他错误先排查项目、服务状态和主机权限。

## 自动运行与维护

定时器启用约 15 秒后首次检查，此后每轮结束约 30 秒后复查。检查 Docker 配置和宿主机 /proc 下的实际网络命名空间，覆盖 API 容器 ID 未变化的重启。修复先核对镜像、本机维护锁、数据库任务状态和私有执行器，暂停两个 Worker 后再次检查。按执行器、业务与恢复节点、Worker 的顺序只重建失联服务。已恢复的 Worker 会短暂停止并恢复，保留原容器。不会重启 API、执行器守护进程、Temporal 或数据库。

任务未排空、维护锁被占用、API 未就绪、容器缺失或人工停止时不强制修复。检查日志，排除阻塞后等待下一轮。中途失败请检查各容器状态，若部分服务已停止，先人工恢复预期运行状态。网络一致不代表任务已成功，恢复后用 scheduler.py 检查 Temporal 和队列，并核对实际任务交付。

外部手工升级前执行 `systemctl stop ros21-network.timer` 并等待 ros21-network.service 结束，维护后执行 `systemctl start ros21-network.timer`。也可在站点根目录放置 .network-maintenance 暂停后续巡检，维护结束后移除该标记。停用自动修复用 `systemctl disable --now ros21-network.timer`。如需回退，等待当前检查结束后恢复备份及原启用状态，再运行 `systemctl daemon-reload`。

默认站点手动诊断命令为 `python3 -I scheduler.py`。诊断会查询 API、Worker 的 DNS 和 TCP，以及 Temporal 的近期轮询。长任务占满 Worker 时轮询可能暂时不活跃，不能单凭轮询时间重建容器。
