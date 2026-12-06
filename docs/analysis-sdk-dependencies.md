# 分析 SDK 依赖与许可证

截至 2026-12-04，从发布方 PyPI 元数据核对了最新版本和 Python 要求。部署采用仓库运行时锁定版本。Linux amd64 Python 3.11.18 验证镜像已成功导入并运行 SDK 的核心组合。

| 项目 | 最新版本 | 最新版 Python | 许可证 | 本次锁定版本或用途 |
| --- | --- | --- | --- | --- |
| [DuckDB](https://github.com/duckdb/duckdb) | 2.0.1 | ≥3.11 | MIT | 2.0.0 |
| [Polars](https://pypi.org/project/polars/) | 2.2.0 | ≥3.11 | MIT | 2.1.0 |
| [PyArrow](https://pypi.org/project/pyarrow/) | 26.0.1 | ≥3.11 | Apache-2.0 | 26.0.0 |
| [Pydantic](https://pypi.org/project/pydantic/) | 2.14.4 | ≥3.10 | MIT | 2.14.2 |
| [pytest](https://pypi.org/project/pytest/) | 9.2.0 | ≥3.10 | MIT | 9.2.0 |
| [Apache Hamilton](https://pypi.org/project/apache-hamilton/) | 1.90.0 | ≥3.10.1, <4 | Apache-2.0 | 1.90.0，独立验证 |
| [Pandera](https://pypi.org/project/pandera/) | 0.36.0 | ≥3.10 | MIT | 运行时已有 0.35.0 |
| [SciPy](https://pypi.org/project/scipy/) | 1.18.1 | ≥3.12 | BSD-3-Clause | Python 3.11 保留 1.16.3 |
| [Statsmodels](https://pypi.org/project/statsmodels/) | 0.15.0 | ≥3.10 | BSD-3-Clause | 运行时已有 0.15.0 |
| [scikit-learn](https://pypi.org/project/scikit-learn/) | 1.9.1 | ≥3.11 | BSD-3-Clause | 运行时已有 1.9.1 |
| [Plotly](https://pypi.org/project/plotly/) | 7.2.0 | ≥3.10 | MIT | 运行时已有 7.1.0 |
| [Jinja2](https://github.com/pallets/jinja/) | 3.1.6 | ≥3.7 | BSD-3-Clause | 运行时已有 3.1.6 |
| [Kedro](https://pypi.org/project/kedro/) | 1.8.0 | ≥3.10 | Apache-2.0 | 工程结构参考 |
| [Agent Skills](https://agentskills.io/specification) | 开放规范 | 不适用 | [规范仓库许可](https://github.com/agentskills/agentskills) | 沿用已有 Cline 分发入口 |

基础构建保留现有科学计算依赖锁。DuckDB、Polars 和 PyArrow 使用已验证的 Linux wheel，任务运行时无需下载。Hamilton 可单独安装在实验镜像内。
