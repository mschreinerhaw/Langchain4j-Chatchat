# 网关接入与证书同步

适用同一 Linux Docker 主机、systemd、Python 3.7+、可写的 Java 17 默认信任库。使用管理员审核过的固定容器名，禁止把 Docker 接口暴露给管理页面。首次部署前检查文件校验值。源码版需在打包机用 javac --release 17 GatewayTrust.java 编译，预编译包无需现场 JDK。

在同步包内以 root 运行，按部署环境替换容器名及服务端实际使用的地址。地址必须已经包含在网关证书 SAN 中。不要填管理端口。

    sh install.sh --gateway llm-gateway-llm-gateway-1 --api runtime-os-app-stage-api-1 --mcp runtime-os-app-stage-mcp-1 --url https://192.168.195.221:8443/v1 --restart-on-change

全量 Linux 安装也可在运行 install-offline.sh 前导出环境变量 MODEL_GATEWAY_URL、MODEL_GATEWAY_API_CONTAINER、MODEL_GATEWAY_MCP_CONTAINER，按需设置 MODEL_GATEWAY_RESTART_ON_CHANGE=true。未指定地址时按原流程安装。服务端模型管理使用同一 Base URL 与网关分配的客户端密钥。同步器不改模型、密钥或路由。主机地址、端口、容器名或协议变化时重新运行安装命令。仅在隔离网络开启 HTTP 监听后使用 http://私网IP:端口/v1 并加 --allow-http 或 MODEL_GATEWAY_ALLOW_HTTP=true。HTTP 不加密，HTTPS 出错不会降级。

同步器从绑定的本机网关容器取得公开证书。API 和 MCP 内独立 Java 进程验证地址、有效期、指纹及 /ready。只为自签终端证书建立 jssecacerts 副本，保留原 cacerts。企业 CA 由运维预配。自定义信任库、只读文件系统需独立部署。此前手动导入过旧证书时可用 --legacy 加原 SHA256 小写无冒号指纹，在生成副本时排除该旧证书。仅信任受管容器，确保 Docker 和网关管理员权限受控。客户端浏览器和其他主机仍需按组织要求分发证书。

退出码 2 表示未完成。查看网关证书管理或接入页、journalctl -u ros21-gateway-trust 和 systemctl status ros21-gateway-trust.timer。每轮结束约 90 秒后复查。waiting 等待就绪，restart_required 等待重启，trusted 表示新的 Java 进程已验证连接。带 --restart-on-change 时仅在两端健康时依次重启需要更新的服务，每轮最多一个，单实例会短暂中断。无健康检查或未允许自动重启时请安排维护窗口重启。换证后有同步等待期。接入检查不验证业务密钥，需再检查服务端模型列表。

停用时运行 systemctl disable --now ros21-gateway-trust.timer 并等待在途检查结束。按原部署配置重建 API、MCP 容器可恢复镜像信任库。不要删除原 cacerts、挂载数据或网关证书。
