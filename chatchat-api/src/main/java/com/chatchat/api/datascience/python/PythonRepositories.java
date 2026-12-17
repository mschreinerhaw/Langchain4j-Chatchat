package com.chatchat.api.datascience.python;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

interface PythonAssetRepository extends JpaRepository<PythonAssetEntity, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<PythonAssetEntity> findLockedByIdAndTenantIdAndOwnerId(String id, String tenantId, String ownerId);

    List<PythonAssetEntity> findByTenantIdAndOwnerIdOrderByCreatedAtDesc(String tenantId, String ownerId);

    Optional<PythonAssetEntity> findByIdAndTenantIdAndOwnerId(String id, String tenantId, String ownerId);

    boolean existsByTenantIdAndOwnerIdAndStatus(String tenantId, String ownerId, String status);
}

interface PythonScriptRepository extends JpaRepository<PythonScriptEntity, String> {
    List<PythonScriptEntity> findByTenantIdAndOwnerIdOrderByUpdatedAtDesc(String tenantId, String ownerId);

    Optional<PythonScriptEntity> findByIdAndTenantIdAndOwnerId(String id, String tenantId, String ownerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<PythonScriptEntity> findLockedByIdAndTenantIdAndOwnerId(String id, String tenantId, String ownerId);

    Optional<PythonScriptEntity> findByAssetIdAndFileName(String assetId, String fileName);

    boolean existsByAssetId(String assetId);
    boolean existsByFolderId(String folderId);
}

interface PythonScriptFolderRepository extends JpaRepository<PythonScriptFolderEntity, String> {
    Optional<PythonScriptFolderEntity> findFirstByIdAndTenantIdAndOwnerId(String id,String tenantId,String ownerId);
    List<PythonScriptFolderEntity> findByTenantIdAndOwnerIdOrderBySortOrderAscNameAsc(String tenantId, String ownerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<PythonScriptFolderEntity> findByIdAndTenantIdAndOwnerId(String id, String tenantId, String ownerId);

    Optional<PythonScriptFolderEntity> findByTenantIdAndOwnerIdAndParentIdAndNameIgnoreCase(String tenantId, String ownerId, String parentId, String name);

    boolean existsByParentId(String parentId);
}

interface PythonScriptVersionRepository extends JpaRepository<PythonScriptVersionEntity, String> {
    Optional<PythonScriptVersionEntity> findByScriptIdAndVersionNumber(String scriptId,int versionNumber);
    List<PythonScriptVersionEntity> findByScriptIdOrderByVersionNumberDesc(String scriptId);

    void deleteByScriptId(String scriptId);
}

interface PythonTemplateRepository extends JpaRepository<PythonTemplateEntity, String> {
    List<PythonTemplateEntity> findByTenantIdOrderByPublishedAtDesc(String tenantId);

    List<PythonTemplateEntity> findByStatus(String status);

    Optional<PythonTemplateEntity> findByIdAndTenantId(String id, String tenantId);

    List<PythonTemplateEntity> findByTenantIdAndStatusAndIdIn(String tenantId, String status, Collection<String> ids);

    Optional<PythonTemplateEntity> findByToolName(String toolName);

    Optional<PythonTemplateEntity> findFirstByScriptIdOrderByPublishedAtDesc(String scriptId);

    List<PythonTemplateEntity> findByScriptIdOrderByPublishedAtDesc(String scriptId);

    boolean existsByAssetId(String assetId);
    boolean existsByScriptId(String scriptId);
}

interface PythonExecutionRepository extends JpaRepository<PythonExecutionEntity, String> {
    List<PythonExecutionEntity> findTop50ByTenantIdAndOwnerIdOrderByStartedAtDesc(String tenantId, String ownerId);
}

interface PythonDataFileRepository extends JpaRepository<PythonDataFileEntity, String> {
    List<PythonDataFileEntity> findByTenantIdAndOwnerIdOrderByCreatedAtDesc(String tenantId, String ownerId);

    Optional<PythonDataFileEntity> findByIdAndTenantIdAndOwnerId(String id, String tenantId, String ownerId);

    List<PythonDataFileEntity> findByStatusAndExpireAtBefore(String status, java.time.Instant expireAt);
}
