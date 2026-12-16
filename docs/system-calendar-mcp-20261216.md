# OpenCode 系统日历

所有 OpenCode Agent 可按需使用 system_calendar。Worker 通过本地 Streamable HTTP 路径 /system-calendar/mcp 接入。Java 核验运行任务身份，日历查询无需用户或资产授权及审批。工具只读，不能传入 SQL、连接信息或修改日历。业务模板仍由独立的 template_workflow 服务鉴权。

| 工具 | 参数（均可另传 market） | 结果 |
| --- | --- | --- |
| get_calendar_context | 无 | 业务时区当前日期、时间及两个独立标记 |
| is_trading_day、is_workday | date | 对应日期标记 |
| get_previous_trading_day、get_next_trading_day | date | 不含当天的相邻交易日 |
| get_trading_days、get_workdays | start、end | 包含首尾的区间内符合条件的日期 |
| offset_trading_day、offset_workday | date、offset | 正数向后、负数向前，零返回已维护的原日期 |

日期使用 YYYY-MM-DD。偏移绝对值最多 3660，区间和偏移搜索跨度最多十年。查询所需的日期或标记缺失、数据源异常时返回 UNKNOWN。综合查询允许部分已知，例如交易日为 true 而工作日为 UNKNOWN。禁止从星期推断，也不自动调整模板业务日期。

日历不返回 dataDate 或 dataAvailability，也不判断当天收盘数据是否就绪。确认数据就绪须另行使用 Java 授权的检查模板、实际更新记录或完成标记。

## 上线

1. 存量 MCP 库先执行 database/migration 下对应数据库的 V20261216_01__mcp_calendar_workday.sql，给原市场日历增加可空 workday 字段。新库已包含此列。
2. 更新 MCP、API 和 OpenCode Worker。业务时区按 chatchat.calendar.business-zone、spring.jackson.time-zone、TZ、Asia/Shanghai 的顺序取值。
3. 未传市场且未配置 chatchat.calendar.default-market 时沿用现有 JDBC 日历。默认 t_xtjyr 两列查询中，ZRR 为自然日，JYR 为映射交易日（yyyyMMdd）。仅当 ZRR = JYR 时，该日才是交易日和系统工作日。映射到其他交易日的自然日不计入工作日区间和偏移。记录缺失、重复或映射日期无效时返回 UNKNOWN。显式配置第三列 is_workday 时使用该列的工作日口径，1 为上班，0 为休息，空值为未知。
4. 默认 JDBC 日历标识为上海证券交易所 SSE。未维护的市场回退到上海，返回 requestedMarket 和实际 market。已维护的独立市场使用原 mcp_market_trading_day 的逐日记录。已维护市场的日期断档或查询异常返回 UNKNOWN，不跨市场拼接。

## 2026-12-16 默认交易日口径复验

221 上 Qwen3.8-27B 任务 temporal-native-6ecf39f1bfbc8332064f7756a4fde999f05687b2002701199979671c10ca0d38 已完成。12 月 13 日的工作日和交易日标记均为 false。12 月 11 日至 14 日两个区间均只返回 11 日与 14 日。14 日偏移 -1 得到 11 日，11 日偏移 +1 得到 14 日。直接查询 MCP 结果一致，未维护日期 1900-01-01 返回 UNKNOWN。

## 2026-12-16 初版联调（自然日口径调整前）

221 环境 Qwen3.8-27B 真实任务，可在监控中按以下任务 ID 查询。

- temporal-native-b9d175d72ba6db724ac4e135c8cb9fee000bc88402568a0d36232fbdece5ab33 查询当日与两个标记。默认源只有自然日、交易日，当日为交易日，工作日及数据可用性未知。
- temporal-native-6d1a2bd2371f701169f9b01b8c1b09eeadf1ab1b01c501ebc0afc0ea0373a572 查询区间、相邻日和偏移。12 月 16 日的前后交易日为 15 日和 17 日，向前两个交易日为 14 日。工作日区间和偏移未知。
- temporal-native-33428d933124bb078fca04506c95cd6f00089d84217b16039be31dfb18bb8694 未维护市场及越界日期返回未知。
- temporal-native-f582826b40496ecc4828e09389f708a36bde2cf8cccc2d1679f519e8cd47ccb9 普通问答没有调用日历。
- temporal-native-af7c9aeb700f90806f88bbcb41e3b527a6505ff265d85ad47950a9c191b08573 同一任务调用日历判断与授权资产搜索。

调休上班、工作日放假和多市场分离通过 H2 集成测试。221 未找到权威工作日标记，未写入测试日历，尚不能用该环境验证实际调休安排。
