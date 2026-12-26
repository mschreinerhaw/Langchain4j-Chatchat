package com.chatchat.api.assets;

import io.minio.*;
import io.minio.errors.ErrorResponseException;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Relative paths only. Silo credentials, physical bucket and tenant prefix stay server-side. */
final class SiloBucketFiles {
    static final int MAX_PAGE_SIZE=100;
    private final MinioClient client;
    private final String bucket,root;
    private final long limit;
    private final Object lock;
    private static final Object[] LOCKS=java.util.stream.IntStream.range(0,64).mapToObj(i->new Object()).toArray();

    SiloBucketFiles(MinioClient client,AssetStorageProperties cfg,String tenant) {
        this.client=client;
        bucket=cfg.getBucket();
        limit=Math.min(Integer.MAX_VALUE-1L,cfg.getMaxFileBytes());
        root="tenants/"+UserAssetService.hash(tenant.getBytes(StandardCharsets.UTF_8))+"/";
        lock=LOCKS[Math.floorMod(root.hashCode(),LOCKS.length)];
    }

    record Item(String name,boolean folder,long size,String modified,String etag,boolean managed) {}
    record Listing(String bucket,String prefix,long limit,boolean managed,List<Item> items,String next) {}
    record Change(String path,String etag,String name) {}
    private static ResponseStatusException error(HttpStatus status,String message) {
        return new ResponseStatusException(status,message);
    }
    static boolean managed(String path) {return path.equals("users")||path.startsWith("users/");}
    static String path(String value,boolean folder) {
        if(value==null||value.isEmpty()&&!folder||value.getBytes(StandardCharsets.UTF_8).length>940
                ||value.indexOf('\\')>=0||value.chars().anyMatch(Character::isISOControl)
                ||value.matches("(?i).*%(?:2e|2f|5c|25).*"))
            throw error(HttpStatus.BAD_REQUEST,"文件路径无效");
        if(value.isEmpty())return "";
        if(folder!=value.endsWith("/"))throw error(HttpStatus.BAD_REQUEST,"目录和文件路径不匹配");
        String base=folder?value.substring(0,value.length()-1):value;
        for(String part:base.split("/",-1))
            if(part.isBlank()||part.equals(".")||part.equals("..")||!part.equals(part.strip()))
                throw error(HttpStatus.BAD_REQUEST,"文件路径无效");
        return value;
    }
    private String key(String relative,boolean folder) {
        path(relative,folder);
        if(managed(relative))throw error(HttpStatus.FORBIDDEN,"平台托管对象请通过用户空间或共享空间管理");
        return root+relative;
    }
    private static String tag(String raw){return raw==null?"":raw.replace("\"","");}

    // A delimiter listing may include prefixes backed only by deleted versions.
    private boolean hasLiveObject(String prefix) throws Exception {
        for(var result:client.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix(prefix)
                .recursive(true).maxKeys(1).build())){
            return result.get().objectName().startsWith(prefix);
        }
        return false;
    }

    Listing list(String prefix,String after,int pageSize) throws Exception {
        path(prefix,true);
        if(pageSize<1||pageSize>MAX_PAGE_SIZE)
            throw error(HttpStatus.BAD_REQUEST,"每页条数应为 1 到 100");
        if(!after.isEmpty()){
            path(after,after.endsWith("/"));
            if(after.indexOf('/')>=0&&after.indexOf('/')!=after.length()-1)
                throw error(HttpStatus.BAD_REQUEST,"分页参数无效");
        }
        String directory=root+prefix;
        List<Item> objects=new ArrayList<>();
        String cursor=after;
        // Limit work even when Silo returns many prefixes containing only deleted versions.
        for(int round=0;round<3;round++){
            int batchSize=pageSize+1;
            var args=ListObjectsArgs.builder().bucket(bucket).prefix(directory).recursive(false)
                .startAfter(directory+cursor).maxKeys(batchSize).build();
            // The SDK groups Contents before CommonPrefixes. Restore S3 byte order
            // within the storage batch before selecting the continuation key.
            var batch=new ArrayList<io.minio.messages.Item>(batchSize);
            for(var result:client.listObjects(args)){
                batch.add(result.get());
                if(batch.size()==batchSize)break;
            }
            batch.sort((a,b)->Arrays.compareUnsigned(a.objectName().getBytes(StandardCharsets.UTF_8),
                b.objectName().getBytes(StandardCharsets.UTF_8)));
            for(var obj:batch){
                String full=obj.objectName();
                if(!full.startsWith(directory)||Arrays.compareUnsigned(full.getBytes(StandardCharsets.UTF_8),
                        (directory+cursor).getBytes(StandardCharsets.UTF_8))<=0)
                    throw error(HttpStatus.BAD_GATEWAY,"存储目录或分页位置不匹配");
                String name=full.substring(directory.length());
                boolean dir=obj.isDir()||name.endsWith("/");
                if(dir&&!hasLiveObject(full)){cursor=name;continue;}
                if(objects.size()==pageSize)
                    return new Listing(bucket,prefix,limit,managed(prefix),objects,cursor);
                objects.add(new Item(dir?name.substring(0,name.length()-1):name,dir,dir?0:obj.size(),
                    dir?null:obj.lastModified().toInstant().toString(),dir?"":tag(obj.etag()),managed(prefix+name)));
                cursor=name;
            }
            if(batch.size()<batchSize)return new Listing(bucket,prefix,limit,managed(prefix),objects,null);
        }
        return new Listing(bucket,prefix,limit,managed(prefix),objects,cursor);
    }

    private StatObjectResponse current(String key,String expected) throws Exception {
        try {
            var stat=client.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
            if(expected==null||expected.isBlank())throw error(HttpStatus.CONFLICT,"同名对象已存在");
            if(!expected.equals(tag(stat.etag())))throw error(HttpStatus.CONFLICT,"文件已更新，请刷新后再试");
            return stat;
        }catch(ErrorResponseException e){
            if(!Set.of("NoSuchKey","NoSuchObject","NotFound").contains(e.errorResponse().code()))throw e;
            if(expected!=null&&!expected.isBlank())throw error(HttpStatus.CONFLICT,"文件已不存在，请刷新");
            return null;
        }
    }
    private static void requireTag(String tag) {
        if(tag==null||!tag.matches("[a-fA-F0-9]{32,64}(-[0-9]+)?"))throw error(HttpStatus.BAD_REQUEST,"缺少有效文件版本");
    }
    byte[] read(String path,String expected) throws Exception {
        requireTag(expected);
        String key=key(path,false);
        var stat=current(key,expected);
        if(stat.size()>limit)throw error(HttpStatus.PAYLOAD_TOO_LARGE,"超过单文件上限");
        var args=GetObjectArgs.builder().bucket(bucket).object(key).matchETag(expected);
        if(stat.versionId()!=null)args.versionId(stat.versionId());
        try(var input=client.getObject(args.build())){
            byte[] bytes=input.readNBytes((int)stat.size()+1);
            if(bytes.length!=stat.size())throw error(HttpStatus.CONFLICT,"下载时文件发生变化");
            return bytes;
        }
    }
    void put(String path,String expected,InputStream data,long size,boolean folder) throws Exception {
        String key=key(path,folder);
        if(path.isEmpty()||folder&&(size!=0||!expected.isEmpty()))throw error(HttpStatus.BAD_REQUEST,"目录参数无效");
        if(size<0||size>limit)throw error(HttpStatus.PAYLOAD_TOO_LARGE,"超过单文件上限");
        if(!expected.isEmpty())requireTag(expected);
        synchronized(lock){
            String base=folder?key.substring(0,key.length()-1):key;
            if(folder)current(base,"");
            if(folder||expected.isEmpty()){
                if(hasLiveObject(base+"/"))
                    throw error(HttpStatus.CONFLICT,"同名目录已存在");
            }
            current(key,expected);
            Map<String,String> check=expected.isEmpty()?Map.of("If-None-Match","*"):Map.of("If-Match","\""+expected+"\"");
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(key).stream(data,size,-1)
                .headers(check).contentType(folder?"application/x-directory":"application/octet-stream").build());
        }
    }
    void remove(Change change) throws Exception {
        String path=change.path();
        boolean folder=path!=null&&path.endsWith("/");
        String key=key(path,folder);
        synchronized(lock){
            var args=RemoveObjectArgs.builder().bucket(bucket).object(key);
            if(folder){
                if(path.isEmpty())throw error(HttpStatus.BAD_REQUEST,"不可删除根目录");
                for(var result:client.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix(key).recursive(true).maxKeys(2).build()))
                    if(!key.equals(result.get().objectName()))throw error(HttpStatus.CONFLICT,"请先清空目录");
            }else{
                requireTag(change.etag());
                current(key,change.etag());
                args.extraHeaders(Map.of("If-Match","\""+change.etag()+"\""));
            }
            client.removeObject(args.build());
        }
    }
    void rename(Change change) throws Exception {
        String name=path(change.name(),false);
        if(name.contains("/"))throw error(HttpStatus.BAD_REQUEST,"只可在当前目录重命名");
        String from=path(change.path(),false);
        String to=from.substring(0,from.lastIndexOf('/')+1)+name;
        synchronized(lock){
            byte[] content=read(from,change.etag());
            put(to,"",new ByteArrayInputStream(content),content.length,false);
            try{remove(change);}
            catch(Exception failure){throw error(HttpStatus.CONFLICT,"已生成新文件，原文件未确认删除，请刷新核对");}
        }
    }
}
