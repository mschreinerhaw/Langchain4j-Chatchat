package com.chatchat.enterprise.repository.identity;

import com.chatchat.enterprise.entity.identity.SysUser;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface SysUserRepository extends JpaRepository<SysUser, String> {
    @Query("""
        select u from SysUser u where u.tenantId = :tenantId
          and lower(u.username) <> 'admin' and lower(u.username) <> :internalUsername
          and (:lookup = '' or locate(:lookup, lower(u.username)) > 0
              or locate(:lookup, lower(u.displayName)) > 0 or u.id = :lookup)
        order by u.username, u.id
        """)
    Slice<SysUser> searchBindableAccounts(@Param("tenantId") String tenantId, @Param("lookup") String lookup,
                                          @Param("internalUsername") String internalUsername, Pageable page);

    /**
     * Finds the by username.
     *
     * @param username the username value
     * @return the matching by username
     */
    Optional<SysUser> findByUsername(String username);

    /**
     * Finds the by tenant id order by username asc.
     *
     * @param tenantId the tenant id value
     * @return the matching by tenant id order by username asc
     */
    List<SysUser> findByTenantIdOrderByUsernameAsc(String tenantId);
}
