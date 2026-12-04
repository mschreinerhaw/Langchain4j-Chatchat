# Hamilton 技术验证

在部署服务器用代理构建隔离测试镜像，安装 `apache-hamilton==1.90.0`，通过 `pip check`。测试容器以非 root 用户在只读、禁网环境执行。基础 SDK 和正式依赖锁独立于 Hamilton。

验证程序 `deploy/docker/python-runtime/analysis-sdk/examples/verify_hamilton.py` 把同一份 Polars 定点金额数据交给 DuckDB 并转为 Arrow，再由 Hamilton 执行 Python 节点。单独请求总负债、组合请求净资产和负债率、空输入处理三项均通过。一次本地测得图构建约 0.72 ms，节点数为四。

本次结果覆盖小图函数发现、输出选择和 DuckDB/Polars/Arrow 数据衔接。跨任务业务复用、大规模节点注册、错误观测和模型成本需要实际任务进一步验证。
