package com.melon.skill.memory;

import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import static com.melon.skill.support.Checks.require;

@Service
@ConditionalOnProperty(prefix="skill-platform.memory", name="enabled", havingValue="true")
final class GitImport {
    record Candidate(String path,String blob,String name,String id,String description,String suggestion,String usageScenario,
                     String dependencies,int otherFiles,String disposition,String error,List<String> available,
                     List<String> required,List<String> references,List<String> selected,String previousCommit,String change) {}
    record Scan(String scanId,String url,String branch,String commit,List<Candidate> candidates,int skippedPaths) {}
    record Selection(String path,String id,String usageScenario,List<String> files,List<String> required) {
        Selection(String path,String id,String usageScenario) {this(path,id,usageScenario,null,null);}
    }
    record Submit(String scanId,List<Selection> selections,List<String> groupIds) {
        Submit(String scanId,List<Selection> selections) { this(scanId,selections,List.of()); }
    }
    record Failure(String path,String id,int status,String reason) {}
    record Result(int created,int unchanged,List<AgentSkills.Ref> drafts,List<Failure> failures) {}
    private record Cached(GitSource.Snapshot tree,Instant expires) {}
    private final Map<String,Cached> cache=new LinkedHashMap<>();
    private final GitSource source;
    private final AgentSkills skills;
    private final SkillStore store;

    private final SceneDirectory directory;
    GitImport(GitSource source,AgentSkills skills,SkillStore store,SceneDirectory directory) {
        this.directory=directory;
        this.source=source;
        this.skills=skills;
        this.store=store;
    }

    Scan scan(GitSource.Request request) { return preview(source.fetch(request)); }

    private static boolean same(AgentSkills.Version v,GitSource.Snapshot tree,String path) {
        return v.git()!=null && v.git().url().equals(tree.url()) && v.git().path().equals(path);
    }

    private static int others(GitSource.Snapshot tree,String path) {
        String dir=path.substring(0,path.length()-8);
        return (int)tree.files().keySet().stream().filter(p->p.startsWith(dir) && !p.equals(path)).count();
    }

    // 文件仅归属最近的 Skill，仓库根入口仅允许三个明确的附属目录。
    private static Map<String,String> available(GitSource.Snapshot tree,String path) {
        String base=path.substring(0,path.length()-8);
        var out=new TreeMap<String,String>();
        tree.files().forEach((file,oid)-> {
            if (!file.startsWith(base) || !tree.assets().containsKey(oid) || file.endsWith("SKILL.md")) return;
            String relative=file.substring(base.length());
            if(base.isEmpty() && !relative.matches("(references|assets|scripts)/.+")) return;
            for(int i=relative.indexOf('/');i>=0;i=relative.indexOf('/',i+1)) {
                if(tree.files().containsKey(base+relative.substring(0,i+1)+"SKILL.md")) return;
            }
            out.put(relative,oid);
        });
        return out;
    }

    private List<AgentSkills.Asset> saveFiles(GitSource.Snapshot tree,String path,List<String> selected) {
        var files=available(tree,path);
        var refs=new ArrayList<AgentSkills.Asset>();
        var seen=new HashSet<String>();
        long bytesUsed=0;
        for(var name:selected==null ? files.keySet() : selected) {
            require(name!=null && GitSource.safePath(name) && files.containsKey(name),"附件不存在、不可读取或不属于当前入口 · "+name);
            require(seen.add(name),"重复附件 · "+name);
            String text=tree.assets().get(files.get(name));
            byte[] bytes=text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            bytesUsed+=bytes.length;
            require(bytesUsed<=GitSource.ASSET_BUDGET,"所选附件合计超过 12 MiB · "+name);
            String digest=Digests.sha256(bytes);
            store.save("skill-asset",digest,0,text);
            refs.add(new AgentSkills.Asset(name,digest,bytes.length));
        }
        return List.copyOf(refs);
    }

    Scan preview(GitSource.Snapshot tree) {
        var versions=skills.versions();
        var counts=tree.documents().stream().collect(Collectors.groupingBy(GitSource.Document::name,Collectors.counting()));
        var candidates=new ArrayList<Candidate>();
        for(var d:tree.documents()) {
            var previous=versions.stream().filter(v->same(v,tree,d.path()) && (v.status()==AgentSkills.Status.DRAFT || v.status()==AgentSkills.Status.PUBLISHED))
                    .max(Comparator.comparingInt(v->v.skill().version())).orElse(null);
            String id=previous==null ? d.name().toLowerCase(Locale.ROOT) : previous.skill().id();
            boolean taken=versions.stream().anyMatch(v->v.skill().id().equals(id) && !same(v,tree,d.path()));
            String disposition=d.error()!=null ? "INVALID" : taken ? "OCCUPIED"
                    : previous!=null ? "UPDATE" : !AgentSkills.validType(d.name()) ? "RENAME"
                    : counts.get(d.name())>1 ? "CHOOSE_SOURCE" : ("/"+d.path()).contains("/_template/") ? "TEMPLATE" : "DRAFT";
            var available=available(tree,d.path());
            var selected=List.copyOf(available.keySet());
            String prefix=d.path().substring(0,d.path().length()-8);
            var references=d.references().stream()
                    .filter(ref->tree.files().containsKey(prefix+ref) || tree.files().keySet().stream()
                            .noneMatch(p->p.startsWith(prefix+ref+"/"))).toList();
            var required=new LinkedHashSet<>(d.required());
            if(previous!=null) previous.git().required().stream().filter(GitSource::safePath).forEach(required::add);
            candidates.add(new Candidate(d.path(),d.blob(),d.name(),id,d.description(),d.suggestion(),
                    previous==null ? d.suggestion() : previous.skill().usageScenario(),d.dependencies(),others(tree,d.path()),disposition,d.error(),selected,
                    List.copyOf(required),references,selected,previous==null ? null : previous.git().commit(),
                    previous==null ? "新增" : previous.git().commit().equals(tree.commit()) ? "相同提交"
                    : previous.git().blob().equals(d.blob()) ? "入口未变，核对附件" : "入口已变"));
        }
        String key=UUID.randomUUID().toString();
        synchronized(cache) {
            cache.values().removeIf(s->s.expires().isBefore(Instant.now()));
            if(cache.size()>=4) cache.remove(cache.keySet().iterator().next());
            cache.put(key,new Cached(tree,Instant.now().plusSeconds(900)));
        }
        return new Scan(key,tree.url(),tree.branch(),tree.commit(),candidates,tree.skippedPaths());
    }

    private GitSource.Snapshot snapshot(String key) {
        synchronized(cache) {
            var entry=cache.get(key);
            if(entry==null || entry.expires().isBefore(Instant.now()))
                throw new ResponseStatusException(HttpStatus.GONE,"扫描结果已过期，请重新扫描");
            return entry.tree();
        }
    }

    Result submit(Submit input) {
        var tree=snapshot(input.scanId());
        // 同一快照的双击和并行重试按批次排队，其他扫描与审核仍可在单项事务之间执行。
        synchronized(tree) {
            return submitItems(tree,input.selections(),input.groupIds());
        }
    }

    private Result submitItems(GitSource.Snapshot tree,List<Selection> selections,List<String> groupIds) {
        require(selections!=null && !selections.isEmpty() && selections.size()<=tree.documents().size(),"请选择要导入的 Skill");
        var docs=tree.documents().stream().collect(Collectors.toMap(GitSource.Document::path,d->d));
        var idCounts=new HashMap<String,Integer>();
        var pathCounts=new HashMap<String,Integer>();
        for(var item:selections) {
            if(item==null) continue;
            idCounts.merge(item.id(),1,Integer::sum);
            pathCounts.merge(item.path(),1,Integer::sum);
        }
        var drafts=new ArrayList<AgentSkills.Ref>();
        var failures=new ArrayList<Failure>();
        int unchanged=0;
        for(var item:selections) {
            String path=item==null ? "" : item.path();
            String id=item==null ? "" : item.id();
            try {
                require(item!=null && AgentSkills.validType(id),"平台 ID 无效，请使用小写字母、数字和短横线");
                require(idCounts.get(id)==1,"同批平台 ID 重复，请选择一个来源或修改别名");
                require(pathCounts.get(path)==1,"同批入口重复");
                var doc=docs.get(path);
                require(doc!=null,"扫描结果中没有该入口");
                require(doc.error()==null,doc.error());
                // 单项事务同时保护版本号、附件和草稿。失败项不影响其他入口。
                var draft=store.transaction(()->saveDraft(tree,doc,item,groupIds));
                if(draft==null) unchanged++;
                else drafts.add(draft);
            } catch(IllegalArgumentException e) {
                failures.add(new Failure(path,id,400,e.getMessage()));
            } catch(ResponseStatusException e) {
                failures.add(new Failure(path,id,e.getStatusCode().value(),e.getReason()));
            } catch(org.springframework.dao.DataAccessException e) {
                org.slf4j.LoggerFactory.getLogger(GitImport.class).error("保存 Git 草稿失败 {}",id,e);
                failures.add(new Failure(path,id,500,"数据库写入失败，请检查服务日志后重试"));
            }
        }
        return new Result(drafts.size(),unchanged,drafts,failures);
    }

    private AgentSkills.Ref saveDraft(GitSource.Snapshot tree,GitSource.Document doc,Selection item,List<String> groupIds) {
        String id=item.id();
        var history=store.revisions(AgentSkills.CATEGORY,id,AgentSkills.Version.class);
        if(history.stream().anyMatch(v->!same(v,tree,doc.path())))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"平台 ID 已被其他来源占用");
        if(history.stream().anyMatch(v->v.status()!=AgentSkills.Status.REJECTED && v.git().commit().equals(tree.commit())))
            return null;
        require(history.stream().noneMatch(v->v.status()==AgentSkills.Status.DRAFT),"已有待审核稿，请先处理");
        var base=history.stream().filter(v->v.status()==AgentSkills.Status.PUBLISHED).findFirst().orElse(null);
        int version=history.isEmpty()?1:history.getFirst().skill().version()+1;
        String scene=AgentSkills.scenario(base==null ? Objects.requireNonNullElse(item.usageScenario(),doc.suggestion())
                : base.skill().usageScenario());
        var view=new AgentSkills.View(id,version,id,doc.name(),doc.description(),doc.content(),scene);
        var required=new LinkedHashSet<>(doc.required());
        if(item.required()!=null) {
            for(String path:item.required()) {
                require(path!=null && GitSource.safePath(path),"必要附件路径无效，请填写文件相对路径 · "+path);
                required.add(path);
            }
        } else if(base!=null) base.git().required().stream().filter(GitSource::safePath).forEach(required::add);
        var origin=new AgentSkills.GitOrigin(tree.url(),tree.branch(),tree.commit(),doc.path(),doc.blob(),doc.name(),
                doc.dependencies(),others(tree,doc.path()),saveFiles(tree,doc.path(),item.files()),List.copyOf(required));
        var draft=new AgentSkills.Version(view,AgentSkills.Status.DRAFT,List.of(),origin,base==null ? 0 : base.skill().version());
        store.save(AgentSkills.CATEGORY,id,version,draft,"DRAFT");
        var result=new AgentSkills.Ref(id,version);
        if(base==null) directory.reserve(result,groupIds);
        return result;
    }
}
