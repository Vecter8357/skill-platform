package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.config.KnowledgeSettings;
import com.melon.skill.retrieval.LexicalRetriever;
import com.melon.skill.retrieval.QueryUnderstanding;
import com.melon.skill.retrieval.VectorIndex;
import com.melon.skill.retrieval.RankFusion;
import com.melon.skill.retrieval.EmbeddingProvider;
import com.melon.skill.retrieval.Reranker;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.*;

import static com.melon.skill.memory.AgentTurnService.missing;
import static com.melon.skill.memory.MemoryTaskContext.fields;
import static com.melon.skill.support.Checks.require;

/** 与轮次同事务。只存版本引用、已展示路径和读取进度，不缓存正文或项目上下文。 */
@Component
@ConditionalOnProperty(prefix="skill-platform.memory",name="enabled",havingValue="true")
final class SceneDelivery {
    static final String CATEGORY="turn-directory";
    static final int LEGACY_PAGE=20;
    static final int PAGE=LEGACY_PAGE;
    private final SceneDirectory directory;
    private final AgentSkills skills;
    private final SkillStore store;
    private final ObjectMapper json;
    private final KnowledgeSettings knowledge;
    private final LexicalRetriever lexical;
    private final VectorIndex vectors;
    private final EmbeddingProvider embeddings;
    private final Reranker reranker;

    SceneDelivery(SceneDirectory directory, AgentSkills skills,SkillStore store,ObjectMapper json,
                  KnowledgeSettings knowledge, LexicalRetriever lexical, VectorIndex vectors,
                  EmbeddingProvider embeddings, Reranker reranker) {
        this.directory=directory;
        this.skills=skills;
        this.store=store;
        this.json=json;
        this.knowledge=knowledge;
        this.lexical=lexical;
        this.vectors=vectors;
        this.embeddings=embeddings;
        this.reranker=reranker;
    }

    // GROUP/ROOT 的 offset 为下一页起点。onlyIds 绑定从上层继承的可见范围。
    record Node(String kind,String id,String parent,int version,int offset,Set<String> onlyIds) {}
    record Session(int revision,List<AgentSkills.Ref> catalog,Map<String,Node> refs,Set<String> expanded,
                   Set<String> first,Set<String> pages,Map<String,String> adoptions,Map<String,Set<String>> scopes) {
        String issue(Node node) {
            for(var entry:refs.entrySet()) if(entry.getValue().equals(node)) return entry.getKey();
            String key="ref."+UUID.randomUUID();
            refs.put(key,node);
            return key;
        }
        Node bound(String ref) {
            var n=refs.get(ref);
            if(n==null) throw missing();
            return n;
        }
        AgentSkills.Ref representative() {
            return refs.values().stream().filter(n->n.kind().equals("SKILL"))
                    .min(Comparator.comparingInt(n->first.contains(n.id())?0:1))
                    .map(n->new AgentSkills.Ref(n.id(),n.version())).orElse(null);
        }
    }
    Session session(String turnId) {
        return store.get(CATEGORY,turnId,0,Session.class).orElseThrow(AgentTurnService::missing);
    }

    int candidateCount() {
        return skills.catalog().size();
    }
    private void persist(String id,Session s) {
        store.save(CATEGORY,id,0,s);
        store.save(AgentTurnService.READS,id,0,new AgentTurnService.ReadCounts(s.first.size(),s.pages.size()));
    }

    Session prepare(String intent,String summary,QueryUnderstanding query,float[] queryVector,
                    boolean allowRerank,String requestId,String turnId) {
        var release=directory.active();
        var positions=release.tree().members();
        var latest=new TreeMap<String,AgentSkills.View>();
        Set<String> held=new HashSet<>();
        directory.pending().forEach(p->held.add(p.id()));
        // 检索只排序，不把项目要求、点名等业务条件放入平台判定。
        for(var v:skills.catalog()) if(!positions.containsKey(v.id())&&!held.contains(v.id())) latest.put(v.id(),v);
        for(var p:positions.values()) if(!p.groups().isEmpty()) {
            var v=skills.version(p.id(),p.version());
            if(v.status()==AgentSkills.Status.PUBLISHED) latest.put(p.id(),v.skill());
        }
        var visible = latest.values().stream().filter(v->v.usageScenario()!=null&&!v.usageScenario().isBlank()).toList();
        List<AgentSkills.View> lexicalOrder = knowledge.isEnabled()
                ? lexical.rank(visible, summary, query == null ? QueryUnderstanding.empty() : query)
                : visible.stream().sorted(Comparator.comparing(AgentSkills.View::id)).toList();
        List<AgentSkills.View> stableOrder = visible.stream().sorted(Comparator.comparing(AgentSkills.View::id)).toList();
        List<AgentSkills.View> ordered = visible.size() <= knowledge.getResultLimit() ? stableOrder
                : knowledge.isActive() ? lexicalOrder
                : visible.stream().sorted(Comparator.comparing(AgentSkills.View::id)).toList();
        if (knowledge.isEnabled() && queryVector != null && visible.size() > knowledge.getResultLimit()) {
                var semanticScores = vectors.rank(visible, queryVector, knowledge.getEmbeddingRevision());
                var semantic = visible.stream().sorted(Comparator.<AgentSkills.View>comparingDouble(v ->
                        -semanticScores.getOrDefault(v.id()+"\u0000"+v.version(),0d)).thenComparing(AgentSkills.View::id)).toList();
                ordered = RankFusion.fuse(lexicalOrder, semantic, knowledge.getRanking().getLexicalWeight(),
                        knowledge.getRanking().getSemanticWeight(), knowledge.getRanking().getRrfK());
                if (allowRerank) ordered = reranker.rerank(summary, ordered, requestId, turnId);
                if (!knowledge.isActive()) ordered = visible.stream().sorted(Comparator.comparing(AgentSkills.View::id)).toList();
        }
        var catalog=ordered.stream().sorted(Comparator.<AgentSkills.View>comparingInt(v -> v.id().equals(intent) ? 0 : 1)
                .thenComparing(AgentSkills.View::id)).map(v->new AgentSkills.Ref(v.id(),v.version())).toList();
        var prepared=new Session(release.version(),catalog,new LinkedHashMap<>(),new HashSet<>(),new HashSet<>(),
                new HashSet<>(),new HashMap<>(),new HashMap<>());
        store.save(CATEGORY,turnId,0,prepared);
        return prepared;
    }

    Session prepare(String intent,String summary,QueryUnderstanding query,boolean allowRerank,
                    String requestId,String turnId) {
        float[] vector = null;
        if (knowledge.isEnabled() && summary != null && !summary.isBlank()) {
            var values = embeddings.embed(List.of(summary), requestId, turnId, "online-retrieval");
            if (!values.isEmpty()) vector = values.getFirst();
        }
        return prepare(intent, summary, query, vector, allowRerank, requestId, turnId);
    }

    ObjectNode begin(AgentTurnService.Turn turn,Session prepared) {
        var s="PENDING".equals(turn.decision())?Objects.requireNonNull(prepared):session(turn.id());
        var result=json.createObjectNode();
        var ctx=new Context(s);
        ctx.list(new Node("ROOT","","",s.revision,0,Set.of()),Set.of(),result);
        persist(turn.id(),s);
        return result;
    }

    /** 目录快照固定普通发布版本。移组、禁用、撤销等收紧操作对进行中的读取立即生效。 */
    private final class Context {
        final Session s;
        final Map<String,SceneDirectory.Group> groups,liveGroups;
        final Map<String,SceneDirectory.Placement> members,liveMembers;
        Context(Session s) {
            this.s=s;
            var live=directory.active();
            var original=live.version()==s.revision?live:directory.release(s.revision);
            groups=original.tree().index();members=original.tree().members();
            liveGroups=live.tree().index();liveMembers=live.tree().members();
        }
        boolean allowed(String group) {
            while(!group.isEmpty()){
                var g=groups.get(group);
                if(g==null||!g.enabled()||!g.equals(liveGroups.get(group))) return false;
                group=g.parent();
            }
            return true;
        }
        boolean visible(String id,String parent) {
            var current=liveMembers.get(id);
            return parent.isEmpty()?current==null:current!=null&&current.groups().contains(parent)&&allowed(parent);
        }
        boolean leadsTo(String group,Set<String> ids) {
            if(ids.isEmpty())return true;
            for(String id:ids){
                var member=members.get(id);
                if(member==null)continue;
                for(String path:member.groups()){
                    if(!visible(id,path))continue;
                    while(!path.isEmpty()){
                        if(group.equals(path))return true;
                        path=groups.get(path).parent();
                    }
                }
            }
            return false;
        }
        void list(Node parent,Set<String> scope,ObjectNode result) {
            if(!allowed(parent.id)) throw missing();
            String id=parent.id;
            List<Node> rows=new ArrayList<>();
            groups.values().stream().filter(g->g.enabled()&&g.parent().equals(id)&&leadsTo(g.id(),scope))
                    .sorted(Comparator.comparing(SceneDirectory.Group::id))
                    .forEach(g->rows.add(new Node("GROUP",g.id(),id,s.revision,0,scope)));
            for(var ref:s.catalog){
                if(!scope.isEmpty()&&!scope.contains(ref.id()))continue;
                var p=members.get(ref.id());
                if(id.isEmpty()?p==null:p!=null&&p.groups().contains(id))
                    rows.add(new Node("SKILL",ref.id(),id,ref.version(),0,Set.of()));
            }
            var items=result.putArray("items");
            int cursor=parent.offset;
            int pageSize = knowledge.isActive() ? Math.max(1, knowledge.getResultLimit()) : LEGACY_PAGE;
            while(cursor<rows.size()&&items.size()<pageSize){
                var n=rows.get(cursor++);
                ObjectNode item;
                if(n.kind.equals("GROUP")){
                    if(!allowed(n.id))continue;
                    var group=groups.get(n.id);
                    item=json.createObjectNode().put("name",group.name()).put("description",group.description())
                            .put("usageScenario",group.usageScenario()).put("prefix",group.prefix())
                            .put("ignoreCase",group.ignoreCase()).put("allowNamedPrefixException",group.allowNamedPrefixException());
                }else{
                    if(!visible(n.id,n.parent))continue;
                    var v=skills.version(n.id,n.version);
                    if(v.status()!=AgentSkills.Status.PUBLISHED)continue;
                    item=json.valueToTree(v.skill().preview());
                }
                items.add(item.put("id",n.id).put("version",n.version).put("kind",n.kind).put("ref",s.issue(n)));
            }
            if(cursor<rows.size()) result.put("nextRef",s.issue(new Node(parent.kind,id,parent.parent,s.revision,cursor,scope)));
        }
    }

    ObjectNode read(AgentTurnService.Turn turn,JsonNode input) {
        if(turn.finished()!=null)throw missing();
        var s=session(turn.id());
        var context=new Context(s);
        var targets=input.path("targets");
        require(targets.isArray() && !targets.isEmpty() && targets.size()<=32,"请提供 1 至 32 个读取目标");
        var result=json.createObjectNode().put("turnId",turn.id());
        var results=result.putArray("results");
        var unique=new HashMap<List<Object>,String>();
        for(var target:targets) {
            fields(target,Set.of("ref","cursor","file","onlyIds"));
            String ref=target.path("ref").asText("");
            Node n=s.bound(ref);
            var row=results.addObject().put("ref",ref).put("kind",n.kind).put("id",n.id).put("version",n.version);
            if(!n.kind.equals("SKILL")){
                require(!target.has("cursor")&&!target.has("file"),"目录不支持正文游标或附件");
                Set<String> scope=n.onlyIds;
                if(target.has("onlyIds")){
                    var ids=target.get("onlyIds");
                    require(n.kind.equals("GROUP")&&n.offset==0&&ids.isArray()&&!ids.isEmpty()&&ids.size()<=32,"目标范围无效");
                    Set<String> filtered=new TreeSet<>();
                    for(var id:ids) {
                        require(AgentSkills.validType(id.textValue())&&(scope.isEmpty()||scope.contains(id.textValue())),"不能扩大成员范围");
                        filtered.add(id.textValue());
                    }
                    scope=filtered;
                }
                if(n.kind.equals("GROUP")) {
                    var previous=s.scopes.putIfAbsent(ref,scope);
                    require(previous==null||previous.equals(scope),"本轮已限定该引用的目标范围");
                    s.expanded.add(n.id);
                }
                context.list(n,scope,row);
                continue;
            }
            require(!target.has("onlyIds"),"只能限定组的成员");
            if(!context.visible(n.id,n.parent))throw missing();
            String file=target.path("file").textValue();
            require(!target.has("file")||file!=null&&GitSource.safePath(file),"附件路径无效");
            require(!target.has("cursor")||target.get("cursor").isIntegralNumber()&&target.get("cursor").canConvertToInt(),"游标无效");
            int cursor=target.path("cursor").asInt();
            String duplicate=unique.putIfAbsent(List.of(n.id,n.version,Objects.toString(file,""),cursor),ref);
            if(duplicate!=null){ row.put("duplicateOf",duplicate); continue; }
            page(s,n,cursor,file,row);
        }
        persist(turn.id(),s);
        return result;
    }

    private void page(Session s,Node n,int cursor,String file,ObjectNode row) {
        var bound=skills.version(n.id,n.version);
        if(bound.status()!=AgentSkills.Status.PUBLISHED||file!=null&&!s.first.contains(n.id))throw missing();
        String text=file==null?bound.skill().content():skills.assetText(bound,file);
        require(cursor>=0 && cursor<text.length() && !Character.isLowSurrogate(text.charAt(cursor)), "游标无效");
        int end=cursor,bytes=0;
        while(end<text.length()){
            int cp=text.codePointAt(end);
            bytes+=cp<128?1:cp<2048?2:cp<65536?3:4;
            if(bytes>2048)break;
            end+=Character.charCount(cp);
        }
        row.put("guidance",text.substring(cursor,end)).put("complete",end==text.length());
        if(file!=null)row.put("file",file);
        else if(cursor==0){
            s.first.add(n.id);
            if(bound.git()!=null)row.set("files",json.valueToTree(bound.git().files()));
        }else s.pages.add(n.id+":"+cursor);
        if(end<text.length())row.put("nextCursor",end);
    }

    Session finish(String turnId,JsonNode body) {
        Session s=session(turnId);
        var entries=body.path("adoptions");
        require(entries.isMissingNode()||entries.isArray(),"adoptions 应为数组");
        for(var entry:entries){
            fields(entry,Set.of("ref","adoption"));
            Node n=s.bound(entry.path("ref").asText(""));
            var usage=entry.path("adoption").asText("");
            require(n.kind.equals("SKILL")&&Set.of("APPLIED","PARTIAL","SKIPPED","UNKNOWN").contains(usage),
                    "仅接受成员的采用反馈");
            require(!(usage.equals("APPLIED")||usage.equals("PARTIAL"))||s.first.contains(n.id),"不能采用未读取的 Skill");
            require(s.adoptions.put(n.id,usage)==null,"同一 Skill 不能重复反馈");
        }
        persist(turnId,s);
        return s;
    }
}
