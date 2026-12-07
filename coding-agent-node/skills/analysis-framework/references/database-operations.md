# Database operations evidence

An absent counter is missing. A measured zero requires a successful and applicable source. Use null and the documented evidence status for missing, failed, unsupported or insufficient observations. Retain the source reference, timestamp, unit and current or cumulative scope. A snapshot without active lock waits cannot establish the absence of historical deadlocks.

Read the catalog's source identifier together with its scope and original columns. Treat global status as instance-wide only when collection specifies GLOBAL. Check the individual field to determine whether it is an instantaneous gauge or cumulative counter. Process lists describe sampled sessions. InnoDB transaction rows describe transactions at collection time. Statement digest summaries contain aggregate SQL statistics rather than a current blocker list. Instance variables can provide server version and capabilities. Preserve the distinction between query sampling time and snapshot persistence time when working with older captures.

Use the actual server version, engine and granted capabilities. For MySQL 5.7, use the applicable `INFORMATION_SCHEMA.INNODB_TRX`, `INNODB_LOCKS` and `INNODB_LOCK_WAITS` views. The waits view requires `PROCESS`. MySQL 8.0.1 and later replace the lock views with `performance_schema.data_locks` and `data_lock_waits`, subject to SELECT privileges. When the version or permission is unknown, describe the evidence gap and leave live queries to an authorized published read-only template.

When the task asks about transaction blocking, include the cumulative `Innodb_row_lock_time` total as a structured metric and report it with the current waiting count. Divide the direct millisecond counter by 1,000 for seconds. Record the cumulative deadlock count with its own availability status. Preserve an unknown per-source acquisition time when the catalog supplies only persistence timestamps.

[MySQL 5.7 lock waits](https://dev.mysql.com/doc/mysql-infoschema-excerpt/5.7/en/information-schema-innodb-lock-waits-table.html)
[MySQL 8.0 lock waits](https://dev.mysql.com/doc/refman/8.0/en/performance-schema-data-lock-waits-table.html)
