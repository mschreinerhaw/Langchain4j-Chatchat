# ROS21 任务监控错误详情增量包

适用于与 d0c52f5d4 / f16c66e1c 监控资源摘要一致的标准目录，以及构建时收录的分目录版本。只更新后台监控页面。工作台脚本合入带版本号的 app.js，保留原 workbench.js 供回滚。无需重启网关、Java 或模型服务。

在 Linux 安装主机使用 Python 3.6 及以上。先在 ZIP 同目录用 sha256sum -c 校验同名 .zip.sha256，解压进入包内。确认安装根目录和本机静态入口，以下端口为示例。

    sha256sum -c SHA256SUMS
    SITE=/opt/ros21
    URL=http://127.0.0.1:18100/monitor/
    python3 update.py check --root "$SITE" --url "$URL"
    python3 update.py apply --root "$SITE" --url "$URL"

检查输出应为 base，安装后应为 target。若已为 target 无需重复安装。入口返回登录页、文件不匹配、磁盘版本混杂时请停止并核对静态资源挂载与代理路由。省略 --url 仅检查磁盘，无法确认站点实际使用这些文件。请保留安装根目录中的隐藏备份。回滚使用同一个包。

    python3 update.py rollback --root "$SITE" --url "$URL"

刷新浏览器，打开已有失败任务，核对错误与修复、执行时间线、模型请求和工作台。按事件序号查看原因与关联标识。任务级终止原因单列，未保存原因的历史事件无法还原。没有调用模型或重新执行任务的必要。

源码构建请在仓库根目录执行 python3 scripts/build-monitor-hotfix.py --out dist。可加 --split-dir 指定经审核的原版目录，其中包含 index.html、app.js、platform-style.css 和 workbench.js。构建使用 Git HEAD 的已提交内容。
