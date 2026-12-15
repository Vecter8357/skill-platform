package com.melon.skill.memory;

import com.melon.skill.access.MemoryAccess;
import com.melon.skill.storage.SkillStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import static com.melon.skill.support.Checks.require;

/** 目录整体发布。Skill 不复制，位置按 ID 维护，组内引用固定版本。 */
@RestController
@RequestMapping("/v1/skill-admin/scenes")
@ConditionalOnProperty(prefix="skill-platform.memory",name="enabled",havingValue="true")
final class SceneDirectory {
    static final String RELEASE="scene-release", WORK="scene-work", KEY="catalog";
    record Group(String id, String parent, String name, String description, String usageScenario,
                 String prefix, boolean ignoreCase, boolean allowNamedPrefixException, boolean enabled) {}
    // 无位置记录为独立，存在记录但没有所属组为暂停。
    record Placement(String id,int version,List<String> groups) {}
    record Tree(List<Group> groups,List<Placement> placements) {
        Map<String,Group> index() { return groups.stream().collect(Collectors.toMap(Group::id,g->g)); }
        Map<String,Placement> members() { return placements.stream().collect(Collectors.toMap(Placement::id,p->p)); }
    }
    record Release(int version,Tree tree,String reviewer,String reason,String time) {}
    record Work(String key,Tree tree) {}
    static final String QUEUE="scene-pending";
    record Save(String key,Tree tree) {}
    record Approval(String key,String reviewer,String reason,boolean confirmed) {}
    private static final Release EMPTY=new Release(0,new Tree(List.of(),List.of()),"","","");
    private final SkillStore store;
    private final MemoryAccess access;
    private final AgentSkills skills;

    SceneDirectory(SkillStore store,MemoryAccess access,AgentSkills skills){
        this.store=store;
        this.access=access;
        this.skills=skills;
    }

    Release active() { return store.get(RELEASE,KEY,0,Release.class).orElse(EMPTY); }
    Release release(int version) {
        return version==0 ? EMPTY : store.get(RELEASE,KEY,version,Release.class).orElseThrow(AgentTurnService::missing);
    }
    Work draft() { return store.get(WORK,KEY,0,Work.class).orElse(new Work("initial",EMPTY.tree())); }
    private Work stage(Tree tree) {
        var work=new Work(UUID.randomUUID().toString(),tree);
        store.save(WORK,KEY,0,work);
        return work;
    }

    // 新导入的组内成员在目录审核通过前不允许出现在独立目录。
    List<Placement> pending() {
        return store.byLifecycle(QUEUE,"HELD",Integer.MAX_VALUE,Placement.class);
    }
    void reserve(AgentSkills.Ref draft,List<String> groups) {
        boolean assigned=groups!=null&&!groups.isEmpty();
        if(assigned) {
            var existing=draft().tree().index();
            require(groups.stream().allMatch(Objects::nonNull)&&new HashSet<>(groups).size()==groups.size()
                    && existing.keySet().containsAll(groups),"请重新选择有效的目标组");
        }
        if(assigned||store.get(QUEUE,draft.id(),0,Placement.class).isPresent())
            store.save(QUEUE,draft.id(),0,new Placement(draft.id(),draft.version(),assigned?groups:List.of()),assigned?"HELD":"DONE");
    }
    @GetMapping
    Object state(@RequestHeader(value="Authorization",required=false) String auth) {
        access.requireAdmin(auth);
        return store.transaction(()->Map.of("active",active(),"draft",draft(),"pending",pending()));
    }

    @GetMapping("/{version}")
    Release history(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable int version) {
        access.requireAdmin(auth);
        require(version>0,"版本无效");
        return release(version);
    }

    @PostMapping("/save")
    Work save(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Save input) {
        access.requireAdmin(auth);
        return store.transaction(()->{
            AgentSkills.checkKey(draft().key(),input.key());
            validate(input.tree(),false);
            return stage(input.tree());
        });
    }

    @PostMapping("/publish")
    Release publish(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Approval input) {
        access.requireAdmin(auth);
        return store.transaction(()->{
            Work work=draft();
            AgentSkills.checkKey(work.key(),input.key());
            require(input.confirmed(),"请核对并确认发布");
            validate(work.tree(),true);
            Release previous=active();
            require(!previous.tree().equals(work.tree()),"目录没有变化");
            var published=new Release(previous.version()+1,work.tree(),ReportText.input(input.reviewer(),64),
                    ReportText.input(input.reason(),240),Instant.now().toString());
            store.save(RELEASE,KEY,published.version(),published);
            store.save(RELEASE,KEY,0,published);
            var positions=work.tree().members();
            for(var p:pending()){
                var accepted=positions.get(p.id());
                if(accepted!=null && accepted.version()>=p.version() && !accepted.groups().isEmpty())
                    store.save(QUEUE,p.id(),0,p,"DONE");
            }
            stage(work.tree());
            return published;
        });
    }

    private void validate(Tree tree,boolean publishing) {
        require(tree!=null && tree.groups()!=null && tree.placements()!=null,"目录结构不完整");
        Map<String,Group> index=new HashMap<>();
        Set<String> occupied=new HashSet<>(), ids=new HashSet<>();
        for(Group g:tree.groups()) {
            require(g!=null && AgentSkills.validType(g.id()) && index.put(g.id(),g)==null,"场景组 ID 无效或重复");
            require(g.parent()!=null && g.name()!=null && !g.name().isBlank() && g.name().length()<=80,"请填写组名称及父位置");
            require(g.description()!=null && g.description().length()<=300 && g.prefix()!=null && g.prefix().length()<=100,"组说明或项目前缀不合法");
            require(!publishing || !AgentSkills.scenario(g.usageScenario()).isBlank(),"发布前请填写组场景 "+g.id());
            require(g.usageScenario()!=null && g.usageScenario().length()<=2000,"组场景过长");
            require(!g.allowNamedPrefixException() || !g.prefix().isBlank(),"点名豁免需要填写项目前缀");
            occupied.add(g.parent());
        }
        for(Group group:tree.groups()){
            var seen=new HashSet<String>();
            for(String id=group.id();!id.isEmpty();id=index.get(id).parent()){
                require(index.containsKey(id),"父组不存在 "+id);
                require(seen.add(id),"场景组不能循环包含 "+id);
            }
        }
        for(Placement p:tree.placements()){
            require(p!=null && AgentSkills.validType(p.id()) && ids.add(p.id()) && p.version()>0 && p.groups()!=null,"Skill 位置无效或重复");
            require(p.groups().size()==new HashSet<>(p.groups()).size() && index.keySet().containsAll(p.groups()),"所属组不存在或重复");
            occupied.addAll(p.groups());
            if(publishing && !p.groups().isEmpty()){
                var v=skills.version(p.id(),p.version());
                require(v.status()==AgentSkills.Status.PUBLISHED && !AgentSkills.scenario(v.skill().usageScenario()).isBlank(),
                        "成员尚未发布、已撤销或缺少场景 "+p.id()+" v"+p.version());
            }
        }
        if(publishing) for(Group g:tree.groups())
            require(occupied.contains(g.id()),"空组不能发布 "+g.name());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(org.springframework.http.HttpStatus.BAD_REQUEST)
    Map<String,String> invalid(IllegalArgumentException e){return Map.of("error",e.getMessage());}
}
