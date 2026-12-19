package com.chatchat.mcpserver.sql.datasource;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SqlDatasourceConfigRepository extends JpaRepository<SqlDatasourceConfig, String> {

    List<SqlDatasourceConfig> findByEnabledTrueOrderByNameAsc();

    Optional<SqlDatasourceConfig> findByNameIgnoreCase(String name);

    Optional<SqlDatasourceConfig> findByToolNameIgnoreCase(String toolName);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    Optional<SqlDatasourceConfig> findOneById(String id);

    long countByCategoryId(String categoryId);
}
