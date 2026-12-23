package com.chatchat.mcpserver.python;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

interface PythonEnvironmentRepository extends JpaRepository<PythonEnvironment, String> {
    @Modifying
    @Query("delete from PythonEnvironment e where e.id = ?1 and e.status in ('DRAFT','DISABLED')")
    int deleteUnpublished(String id);

    List<PythonEnvironment> findByStatusOrderByNameAsc(String status);

    List<PythonEnvironment> findAllByOrderByUpdatedAtDesc();
}

interface PythonTemplateAssetRepository extends JpaRepository<PythonTemplate, String> {
    boolean existsByEnvironmentId(String id);

    @Modifying
    @Query("delete from PythonTemplate t where t.id = ?1 and t.status = 'DISABLED'")
    int deleteUnpublished(String id);

    List<PythonTemplate> findByStatus(String status);

    List<PythonTemplate> findByTenantIdAndStatus(String tenantId, String status);

    java.util.Optional<PythonTemplate> findByIdAndTenantId(String id, String tenantId);

    List<PythonTemplate> findAllByOrderByUpdatedAtDesc();
}

interface PythonRuntimeExecutionRepository extends JpaRepository<PythonExecution, String> {
    boolean existsByEnvironmentIdAndStatus(String id, String status);
    boolean existsByTemplateIdAndStatus(String id, String status);
}
