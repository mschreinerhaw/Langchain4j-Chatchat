package com.chatchat.api.assets;

import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(prefix="chatchat.assets", name="enabled", havingValue="true")
public class SharedSpaceService {
    public static final String MANAGE = "system:permission-center:manage";
    public record Space(String id, String name, boolean archived, long quotaBytes, long usedBytes, String access) {}
    public record Member(String userId, String access) {}
    public record File(String id, String name, long size, String sha256, String state, long createdAt) {}
    public record Download(String name, byte[] bytes) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final UserAssetService assets;
    private final AssetStorageProperties settings;

    public SharedSpaceService(JdbcTemplate jdbc, PlatformTransactionManager manager, UserAssetService assets,
                              AssetStorageProperties settings) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.assets = assets;
        this.settings = settings;
    }

    public List<Space> list(String tenant, String user, boolean admin) {
        String columns = "select s.id,s.name,s.archived,w.quota_bytes,w.used_bytes,";
        String join = " from runtime_shared_space s join runtime_user_workspace w on w.id=s.workspace_id";
        var mapper = (org.springframework.jdbc.core.RowMapper<Space>) (rs, row) ->
            new Space(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getLong(4), rs.getLong(5), rs.getString(6));
        if (admin) return jdbc.query(columns+"'ADMIN'"+join+" where s.tenant_id=? order by s.name", mapper, tenant);
        return jdbc.query(columns+"m.access_level"+join+" join runtime_shared_space_member m on m.space_id=s.id"
            +" where s.tenant_id=? and m.user_id=? and s.archived=false order by s.name", mapper, tenant, user);
    }

    public String create(String tenant, String name, long quota) {
        String id = UUID.randomUUID().toString();
        var owner = owner(tenant,id);
        try {
            tx.executeWithoutResult(status -> {
                jdbc.update("insert into runtime_user_workspace(id,tenant_id,user_id,quota_bytes,used_bytes,created_at) values(?,?,?,?,?,?)",
                    owner.id(), owner.tenant(), owner.user(), quota(quota), 0, System.currentTimeMillis());
                jdbc.update("insert into runtime_shared_space(id,tenant_id,workspace_id,name) values(?,?,?,?)", id,tenant,owner.id(),name(name));
            });
        } catch (DuplicateKeyException duplicate) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"共享空间名称已存在");
        }
        return id;
    }

    public void update(String tenant, String id, String name, long quota, boolean archived) {
        try {
            tx.executeWithoutResult(status -> {
                var owner = lock(tenant,id,null,true,false);
                setQuota(owner,quota);
                jdbc.update("update runtime_shared_space set name=?, archived=? where id=? and tenant_id=?",name(name),archived,id,tenant);
            });
        } catch (DuplicateKeyException duplicate) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"共享空间名称已存在");
        }
    }

    public UserAssetService.Space personalQuota(String tenant, String user, Long quota) {
        var owner = new UserAssetService.Owner(tenant,user);
        assets.space(owner);
        return tx.execute(status -> {
            if (quota != null) setQuota(owner,quota);
            return jdbc.queryForObject("select quota_bytes,used_bytes from runtime_user_workspace where id=?",
                (rs,row) -> new UserAssetService.Space(rs.getLong(1),rs.getLong(2)),owner.id());
        });
    }

    public List<Member> members(String tenant, String id) {
        return tx.execute(status -> {
            lock(tenant,id,null,true,false);
            return jdbc.query("select user_id,access_level from runtime_shared_space_member where space_id=? order by user_id",
                (rs,row) -> new Member(rs.getString(1),rs.getString(2)),id);
        });
    }

    public void assign(String tenant, String id, String user, String access) {
        if (access != null && !List.of("READER","EDITOR").contains(access))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"无效的成员权限");
        tx.executeWithoutResult(status -> {
            lock(tenant,id,null,true,false);
            jdbc.update("delete from runtime_shared_space_member where space_id=? and user_id=?",id,user);
            if (access != null)
                jdbc.update("insert into runtime_shared_space_member(space_id,user_id,access_level) values(?,?,?)",id,user,access);
        });
    }

    public List<File> files(String tenant, String id, String user, boolean admin, boolean trash, int page) {
        return tx.execute(status -> {
            var owner = lock(tenant,id,user,admin,trash);
            return jdbc.query("select id,file_name,size_bytes,sha256,state,created_at from runtime_workspace_file"
                +" where workspace_id=? and state=? order by created_at desc,id limit 25 offset ?",
                (rs,row) -> new File(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getString(4),rs.getString(5),rs.getLong(6)),
                owner.id(),trash?"SHARED_TRASHED":"AVAILABLE",25L*(Math.max(1,page)-1));
        });
    }

    public void upload(String tenant, String id, String user, boolean admin, String name, byte[] bytes) {
        tx.executeWithoutResult(status -> {
            var owner = lock(tenant,id,user,admin,true);
            if (bytes.length == 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请选择非空文件");
            String digest = UserAssetService.hash(bytes);
            Long trashed = jdbc.queryForObject("select count(*) from runtime_workspace_file where workspace_id=?"
                +" and file_name=? and sha256=? and state='SHARED_TRASHED'",Long.class,owner.id(),name,digest);
            if (trashed != null && trashed > 0) throw new ResponseStatusException(HttpStatus.CONFLICT,"该文件在回收站中，请先恢复");
            assets.store(owner,UserAssetService.Kind.DATASET,"","","shared-space-upload",name,"application/octet-stream",bytes);
        });
    }

    public Download download(String tenant, String id, String user, boolean admin, String file) {
        return tx.execute(status -> {
            var owner = lock(tenant,id,user,admin,false);
            var metadata = assets.get(owner,file);
            if (!"AVAILABLE".equals(metadata.state())) throw missing();
            return new Download(metadata.fileName(),assets.read(owner,file));
        });
    }

    public void trash(String tenant, String id, String user, boolean admin, String file, boolean restore) {
        tx.executeWithoutResult(status -> {
            var owner = lock(tenant,id,user,admin,true);
            String before = restore ? "SHARED_TRASHED" : "AVAILABLE";
            String after = restore ? "AVAILABLE" : "SHARED_TRASHED";
            if (jdbc.update("update runtime_workspace_file set state=? where workspace_id=? and id=? and state=?",
                after,owner.id(),file,before) == 0) throw missing();
        });
    }

    private UserAssetService.Owner lock(String tenant, String id, String user, boolean admin, boolean write) {
        var rows = jdbc.query("select archived from runtime_shared_space where tenant_id=? and id=? for update",
            (rs,row) -> rs.getBoolean(1), tenant,id);
        if (rows.isEmpty() || rows.get(0) && !admin) throw missing();
        if (!admin) {
            var access = jdbc.queryForList("select access_level from runtime_shared_space_member where space_id=? and user_id=?",String.class,id,user);
            if (access.isEmpty()) throw missing();
            if (write && !"EDITOR".equals(access.get(0)))
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,"该空间仅允许读取");
        }
        return owner(tenant,id);
    }

    private void setQuota(UserAssetService.Owner owner, long limit) {
        quota(limit);
        if (jdbc.update("update runtime_user_workspace set quota_bytes=? where id=? and used_bytes<=?",limit,owner.id(),limit)==0)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"配额不能低于当前使用量");
    }
    private long quota(long limit) {
        if (limit < settings.getMaxFileBytes() || limit > 1024L*1024*1024*1024)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"配额必须介于单文件上限与 1 TiB 之间");
        return limit;
    }
    private static UserAssetService.Owner owner(String tenant, String id) {
        return new UserAssetService.Owner("shared-space:"+UserAssetService.hash(tenant.getBytes(java.nio.charset.StandardCharsets.UTF_8)),id);
    }
    private static String name(String name) {
        if (name == null || name.isBlank() || name.strip().length()>100 || name.chars().anyMatch(Character::isISOControl))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请输入有效的共享空间名称");
        return name.strip();
    }
    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND,"空间或文件不存在");
    }
}
