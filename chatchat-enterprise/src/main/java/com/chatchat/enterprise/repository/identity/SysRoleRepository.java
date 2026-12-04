package com.chatchat.enterprise.repository.identity;

import com.chatchat.enterprise.entity.identity.SysRole;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;

import java.util.List;
import java.util.Optional;
import java.util.Collection;

public interface SysRoleRepository extends JpaRepository<SysRole, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from SysRole r where r.id = :id")
    Optional<SysRole> findByIdForUpdate(@Param("id") String id);

    List<SysRole> findByTenantIdAndIdIn(String tenantId, Collection<String> ids);
    /**
     * Finds the by tenant id order by role name asc.
     *
     * @param tenantId the tenant id value
     * @return the matching by tenant id order by role name asc
     */
    List<SysRole> findByTenantIdOrderByRoleNameAsc(String tenantId);

    /**
     * Finds the by tenant id and role code.
     *
     * @param tenantId the tenant id value
     * @param roleCode the role code value
     * @return the matching by tenant id and role code
     */
    Optional<SysRole> findByTenantIdAndRoleCode(String tenantId, String roleCode);
}
