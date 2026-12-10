# Native Worker 引擎许可

Worker 镜像将上游许可原文安装到 `/opt/runtime-os/licenses/`。OpenCode 构建脚本校验发布包及许可文件的 SHA-256。

| 引擎及版本 | 上游来源 | SHA-256 |
| --- | --- | --- |
| OpenCode v2.5.1，Linux x64 发布包 | [官方发布](https://github.com/anomalyco/opencode/releases/tag/v2.5.1) | `44fb9fb3de611c98ea42a1f5b5fc016952044f69afafd392b86f867b64291def` |
| OpenCode MIT License | [v2.5.1 LICENSE](https://github.com/anomalyco/opencode/blob/v2.5.1/LICENSE) | `625f0f619133f89bbbb2abe37369613dfa1885eba1e50d02170deb62bb42cb6b` |
| Cline 4.1.28，SDK 源码版本 `cbc7d1419a74464c622117a740fdfe87a5e0a7b2` Apache 2.0 License | [固定版本 LICENSE](https://github.com/cline/cline/blob/cbc7d1419a74464c622117a740fdfe87a5e0a7b2/LICENSE) | `f704446a5f1271608805598b557e4288cf8580477ea038c9c3d8b361f693f6b8` |

两个固定源码版本的根目录均无 `NOTICE`。正式发行前需按实际镜像核对基础镜像、Node 依赖、Python 依赖和 OpenCode 预编译包的第三方许可与随包声明，并保留适用的上游声明及版权原文。
