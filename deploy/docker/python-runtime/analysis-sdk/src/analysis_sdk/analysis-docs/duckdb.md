## guide | Parquet | 列裁剪 惰性扫描 投影 过滤
在 SDK 中通过 catalog 的 tableName 执行 SELECT，显式选列和过滤。由 SDK 管理授权 Parquet 扫描。引擎提供的 read_parquet 路径访问不代表在当前任务中可直接使用。

## error | Conversion Error | ConversionException 类型转换 失败
转换目标类型与输入不符。先核对类型和异常值。用 try_cast 将无法转换的值标为 NULL，单独统计非空输入转换失败的数量，避免静默丢失。
