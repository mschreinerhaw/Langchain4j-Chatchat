## guide | LazyFrame | 惰性计算 延迟执行 列裁剪 过滤
对已有 df 调用 df.lazy().select("k").filter(pl.col("k").is_not_null()).collect()。collect 返回 DataFrame。已加载的 DataFrame 转为惰性计划不会消除之前的加载成本。

## error | TypeError | Cannot pass a dictionary as a single positional argument
Polars select 或 with_columns 若传入命名表达式字典，使用 df.select(**expressions)；若需要列名，使用 df.select(list(mapping.keys()))。仅适用于该字典参数错误。
