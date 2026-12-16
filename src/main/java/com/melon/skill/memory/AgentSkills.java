package com.melon.skill.memory;

import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Objects;
import java.util.UUID;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.ApplicationEventPublisher;
import com.melon.skill.retrieval.PublishedSkillEvent;

import static com.melon.skill.support.Checks.require;

/** 归纳产生的 Agent Skill 版本库。公开目录只读取经管理员确认的版本。 */
@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class AgentSkills {
    public static final String CATEGORY = "agent-skill";
    public enum Status { DRAFT, PUBLISHED, REJECTED, REVOKED }

    public record View(String id, int version, String taskType, String title, String description, String content,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       String usageScenario) {
        View(String id, int version, String taskType, String title, String description, String content) {
            this(id,version,taskType,title,description,content,null);
        }
        Preview preview() { return new Preview(id,version,description,usageScenario); }
    }
    record Preview(String id, int version, String description, String usageScenario) {}
    record Source(String traceId, int revision, List<String> legacyCandidates) {}
    record Asset(String path,String sha256,int bytes) {}
    record GitOrigin(String url,String branch,String commit,String path,String blob,String originalName,
                     String dependencies,int otherFiles,List<Asset> files,List<String> required) {}
    public record Version(View skill, Status status, List<Source> sources, GitOrigin git, Integer baseline) {
        Version(View skill, Status status,List<Source> sources) { this(skill,status,sources,null,null); }
        Version state(Status next) { return new Version(skill,next,sources,git,baseline); }
    }
    record Ref(String id, int version) {}

    private final SkillStore store;
    private final EvidenceAssembler assembler;
    private final ApplicationEventPublisher events;
    private final AtomicReference<List<View>> publishedCache = new AtomicReference<>();
    AgentSkills(SkillStore store, EvidenceAssembler assembler, ApplicationEventPublisher events) {
        this.store = store; this.assembler = assembler; this.events = events;
    }

    void invalidatePublishedCache() { publishedCache.set(null); }

    List<Version> versions() { return store.list(CATEGORY, Version.class); }

    static final String REVIEWS = "skill-review";
    static final String DECISIONS = "skill-approval";

    record RuleApproval(String ruleId, String actionRef, String fallbackRef) {}
    record Approval(String id, int version, String result, String reason, String timestamp,
                    String reviewer, List<RuleApproval> rules, String reviewKey) {}
    record DraftResult(Version version, boolean created) {}
    record Details(Version version, SkillSpec.Review review, Approval approval, String reviewKey, List<EvidenceAssembler.Sample> evidence, Approval revocation) {}

    List<View> directory() {
        return latest(versions().stream().filter(v -> v.git()==null && v.status()!=Status.REVOKED && !rejected(v.skill())).map(Version::skill).toList());
    }

    private boolean rejected(View v) {
        return store.get(DECISIONS,v.id(),v.version(),Approval.class).map(a -> "REJECTED".equals(a.result())).orElse(false);
    }

    View baseline(String type) {
        return versions().stream().filter(v -> v.git()==null && v.status()==Status.PUBLISHED && v.skill().id().equals(type))
                .map(Version::skill).max(Comparator.comparingInt(View::version)).orElse(null);
    }

    private static List<String> changes(SkillSpec old, SkillSpec next) {
        var before = new LinkedHashMap<String,SkillSpec.Rule>();
        if (old != null) old.rules().forEach(r -> before.put(r.id(),r));
        List<String> changes = new ArrayList<>();
        for (var rule : next.rules()) {
            var prior = before.remove(rule.id());
            if (prior == null) changes.add("新增 "+rule.id());
            else if (!List.of(prior.when(),prior.action(),prior.check(),prior.fallback())
                    .equals(List.of(rule.when(),rule.action(),rule.check(),rule.fallback()))) changes.add("修改 "+rule.id());
        }
        before.keySet().forEach(id -> changes.add("删除 "+id+"，请复核原分支是否仍适用"));
        return changes;
    }

    String render(SkillSpec spec, List<EvidenceAssembler.Sample> samples) {
        String content = SkillMarkdownRenderer.render(spec,store);
        require(!content.matches("(?s).*\\bcall-[0-9]+\\b.*"),"正文包含模型调用编号");
        for (var sample : samples) {
            require(!content.contains(sample.traceId()) || sample.traceId().length()<8,"正文包含来源编号");
            for (var tool : sample.tools()) {
                if (tool.call()!=null && tool.call().length()>=6) require(!content.contains(tool.call()),"正文包含调用编号");
            }
        }
        return content;
    }

    DraftResult draft(SkillSpec spec, List<Source> sources, List<EvidenceAssembler.Sample> samples,
                      View base, String model) {
        String type = spec.taskType();
        if (!Objects.equals(base,baseline(type))) throw new ResponseStatusException(HttpStatus.CONFLICT,"基线版本已更新");
        require(versions().stream().noneMatch(v->v.git()!=null && v.skill().id().equals(type)),"该 ID 已由 Git 来源占用");
        var support = spec.validate(type,samples);
        String content = render(spec,samples);
        var prior = versions().stream().filter(item -> item.skill().id().equals(type))
                .max(Comparator.comparingInt(item -> item.skill().version())).orElse(null);
        int version = prior==null ? 1 : prior.skill().version()+1;
        var old = base==null ? null : store.get(REVIEWS,type,base.version(),SkillSpec.Review.class)
                .map(SkillSpec.Review::spec).orElse(null);
        var review = new SkillSpec.Review(spec,samples.stream().map(EvidenceAssembler.Sample::key).toList(),
                support,spec.detectConflicts(samples),changes(old,spec),model,MemoryModel.PROMPT,
                base==null ? 0 : base.version(),Instant.now().toString());
        if (prior!=null && prior.status()!=Status.REVOKED && !rejected(prior.skill()) && prior.skill().content().equals(content)) {
            var current = store.get(REVIEWS,type,prior.skill().version(),SkillSpec.Review.class);
            if (current.isPresent() && review.conflicts().equals(current.get().conflicts())) {
                store.save("skill-observation",UUID.randomUUID().toString(),0,review);
                if (prior.status()==Status.DRAFT) {
                    prior = new Version(prior.skill(),Status.DRAFT,List.copyOf(sources),null,review.baseline());
                    store.save(CATEGORY,type,prior.skill().version(),prior,Status.DRAFT.name());
                    store.save("skill-spec",type,prior.skill().version(),spec);
                    store.save(REVIEWS,type,prior.skill().version(),review);
                }
                return new DraftResult(prior,false);
            }
        }
        String scenario=base==null ? "" : Objects.toString(base.usageScenario(),"");
        var view = new View(type,version,type,spec.title(),spec.description(),content,scenario);
        var result = new Version(view,Status.DRAFT,List.copyOf(sources),null,review.baseline());
        store.save(CATEGORY,type,version,result,Status.DRAFT.name());
        store.save("skill-spec",type,version,spec);
        store.save(REVIEWS,type,version,review);
        return new DraftResult(result,true);
    }

    Details details(String id, int version) {
        var current = version(id,version);
        var review = store.get(REVIEWS,id,version,SkillSpec.Review.class).orElse(null);
        String reviewKey = review==null && current.git()==null && current.skill().usageScenario()==null && current.baseline()==null
                ? null : Digests.sha256(store.bytes(java.util.Arrays.asList(current,review)));
        return new Details(current,review,store.get(DECISIONS,id,version,Approval.class).orElse(null),reviewKey,
                review==null ? List.of() : review.snapshots().stream()
                        .map(key -> store.get(EvidenceAssembler.SNAPSHOTS,key,0,EvidenceAssembler.Sample.class).orElseThrow()).toList(),
                store.get("skill-revocation",id,version,Approval.class).orElse(null));
    }

    Approval reject(String id, int version, String reason, String reviewKey) {
        return store.transaction(() -> {
            var current = version(id,version);
            require(current.status()==Status.DRAFT,"只能驳回待审稿");
            if (reviewKey != null) checkKey(details(id,version).reviewKey(), reviewKey);
            var result = new Approval(id,version,"REJECTED",ReportText.input(reason,240),Instant.now().toString(),null,null,reviewKey);
            store.save(DECISIONS,id,version,result);
            store.save(CATEGORY,id,version,current.state(Status.REJECTED),Status.REJECTED.name());
            return result;
        });
    }

    // 人工确认业务约定和回退依据，不能把待核验观察升级为业务验收。
    private static void checkApproval(Details details, MemoryController.Confirmation confirmation) {
        require(confirmation.reviewKey()!=null,"结构化草稿须先读取审核详情");
        if (!details.reviewKey().equals(confirmation.reviewKey()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"审核材料已更新，请重新核对");
        ReportText.input(confirmation.reviewer(),64);
        var pending = new LinkedHashMap<String,SkillSpec.Support>();
        details.review().support().forEach(s -> pending.put(s.ruleId(),s));
        require(confirmation.rules()!=null && confirmation.rules().size()==pending.size(),"请逐条确认动作和回退依据");
        for (var item : confirmation.rules()) {
            require(item!=null,"缺少规则审核记录");
            var rule = pending.remove(item.ruleId());
            require(rule!=null,"审核的规则不存在或重复");
            if ("OBSERVED".equals(rule.level()) || item.actionRef()!=null)
                ReportText.input(item.actionRef(),120);
            ReportText.input(item.fallbackRef(),120);
        }
    }

    View publish(String id, int version, MemoryController.Confirmation confirmation) {
        return store.transaction(() -> {
            Version current = version(id, version);
            if (current.status() == Status.PUBLISHED) return current.skill();
            require(current.status()==Status.DRAFT && !rejected(current.skill()),"只能发布待审核稿");
            var details = details(id,version);
            var review = details.review();
            if (details.reviewKey()!=null) {
                checkKey(details.reviewKey(),confirmation.reviewKey());
                ReportText.input(confirmation.reviewer(),64);
                require(current.skill().usageScenario()!=null && !current.skill().usageScenario().isBlank(),"请填写使用场景后重新审核");
                if(current.baseline()!=null && current.baseline()!=activeVersion(id))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"生效版本已改变，请重新生成草稿");
            }
            if(current.git()!=null) {
                var git=current.git();
                var included=git.files().stream().map(Asset::path).collect(java.util.stream.Collectors.toSet());
                var missing=git.required().stream().filter(path->!included.contains(path)).toList();
                require(missing.isEmpty(),id+" 缺少必要附件，无法发布 · "+String.join("、",missing));
                for(var asset:git.files()) assetText(current,asset.path());
                if(git.otherFiles()>0 || !git.dependencies().isBlank())
                    require(confirmation.dependenciesConfirmed(),"须确认依赖与附件清单");
            }
            if (review!=null) {
                require(review.conflicts().isEmpty(),"存在未解决的规则冲突");
                checkApproval(details,confirmation);
                var base = baseline(id);
                if ((base==null ? 0 : base.version())!=review.baseline())
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"生效版本已改变，请重新归纳");
                for (var sample : details.evidence()) {
                    if (!assembler.get(sample.traceId()).key().equals(sample.key()))
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"来源或验收已改变，请重新归纳");
                }
            }
            store.save(CATEGORY,id,version,current.state(Status.PUBLISHED),Status.PUBLISHED.name());
            invalidatePublishedCache();
            events.publishEvent(new PublishedSkillEvent(current.skill()));
            store.save(DECISIONS,id,version,new Approval(id,version,"APPROVED","管理员确认发布",Instant.now().toString(),
                    details.reviewKey()==null ? null : confirmation.reviewer(),review==null ? null : confirmation.rules(),details.reviewKey()));
            return current.skill();
        });
    }

    String assetText(Version version,String path) {
        if(version.git()==null) throw missing();
        var asset=version.git().files().stream().filter(f->f.path().equals(path)).findFirst().orElseThrow(AgentSkills::missing);
        String text=store.get("skill-asset",asset.sha256(),0,String.class).orElseThrow(AgentSkills::missing);
        if(!Digests.sha256(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)).equals(asset.sha256())) throw missing();
        return text;
    }

    Version revoke(String id,int number,MemoryController.Revoke input) {
        return store.transaction(()->{
            var details=details(id,number);
            var current=details.version();
            require(current.status()==Status.PUBLISHED && input.confirmed(),"需要明确撤销已发布版本");
            checkKey(details.reviewKey(),input.reviewKey());
            var revoked=current.state(Status.REVOKED);
            store.save(CATEGORY,id,number,revoked,Status.REVOKED.name());
            invalidatePublishedCache();
            store.save("skill-revocation",id,number,new Approval(id,number,"REVOKED",ReportText.input(input.reason(),240),
                    Instant.now().toString(),ReportText.input(input.reviewer(),64),null,details.reviewKey()));
            return revoked;
        });
    }

    public View published(String id, int version) {
        var current = version(id, version);
        if (current.status() != Status.PUBLISHED) throw missing();
        return current.skill();
    }

    public List<View> catalog() {
        var cached = publishedCache.get();
        if (cached != null) return cached;
        var computed = latest(versions().stream().filter(item -> item.status() == Status.PUBLISHED)
                .map(Version::skill).toList());
        publishedCache.compareAndSet(null, computed);
        return publishedCache.get();
    }

    private static List<View> latest(List<View> values) {
        var result = new LinkedHashMap<String, View>();
        values.stream().sorted(Comparator.comparing(View::id).thenComparing(View::version, Comparator.reverseOrder()))
                .forEach(item -> result.putIfAbsent(item.id(), item));
        return List.copyOf(result.values());
    }

    int activeVersion(String id) {
        return catalog().stream().filter(s->id.equals(s.id())).mapToInt(View::version).findFirst().orElse(0);
    }

    static void checkKey(String expected,String actual) {
        if (!Objects.equals(expected,actual))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"审核材料已更新，请重新核对");
    }

    static String scenario(String value) {
        String text=Objects.toString(value,"").strip();
        require(text.length()<=2000 && !text.contains("\u0000"),"场景限 2000 字");
        return text;
    }

    Version editScenario(String id,int version,String key,String value) {
        return store.transaction(()-> {
            var details=details(id,version);
            var current=details.version();
            checkKey(details.reviewKey(),key);
            require(current.status()==Status.DRAFT || current.status()==Status.PUBLISHED,"只能编辑草稿或生效版本");
            String scene=scenario(value);
            require(!scene.isEmpty(),"使用场景不能为空");
            var s=current.skill();
            int next=version;
            int baseline=current.baseline()==null ? activeVersion(id) : current.baseline();
            if(current.status()==Status.PUBLISHED) {
                require(activeVersion(id)==version,"请从当前生效版本编辑");
                var history=versions().stream().filter(v->v.skill().id().equals(id)).toList();
                require(history.stream().noneMatch(v->v.status()==Status.DRAFT),"已有草稿，请先处理");
                next=history.stream().mapToInt(v->v.skill().version()).max().orElseThrow()+1;
                baseline=version;
                var r=details.review();
                if(r!=null) {
                    store.save(REVIEWS,id,next,new SkillSpec.Review(r.spec(),r.snapshots(),r.support(),r.conflicts(),
                            List.of("修改使用场景"),r.modelVersion(),r.promptVersion(),baseline,Instant.now().toString()));
                    store.save("skill-spec",id,next,r.spec());
                }
            }
            var draft=new Version(new View(id,next,s.taskType(),s.title(),s.description(),s.content(),scene),
                    Status.DRAFT,current.sources(),current.git(),baseline);
            store.save(CATEGORY,id,next,draft,"DRAFT");
            return draft;
        });
    }

    Version version(String id, int version) {
        require(validType(id) && version > 0, "无效的 Skill 版本");
        return store.get(CATEGORY, id, version, Version.class).orElseThrow(AgentSkills::missing);
    }

    static boolean validType(String type) { return type != null && type.matches("[a-z0-9]+(?:-[a-z0-9]+)*") && type.length() <= 64; }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Skill 版本不可用");
    }
}
