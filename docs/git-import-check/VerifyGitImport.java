package com.melon.skill.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melon.skill.storage.SkillStore;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.SkillApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Offline fixture. Reads only Git objects and uses a new, in-memory H2 database. */
public final class VerifyGitImport {
    static final String REPO = "https://github.com/anbeime/skill.git";
    static final String COMMIT = "1f7a54a4e02fcd69289d7003be33ae2f10b85bc9";
    static final String SAMPLE = "frontend-design";
    static final String SCENARIO = "仅用于前端页面设计。未明确点名时，当前项目名须以 mc 开头，忽略大小写。"
            + "项目未知时跳过。用户本轮明确要求使用时可跨项目，明确禁用时始终跳过。";
    static final ObjectMapper JSON = new ObjectMapper();
    static final Pattern HEADER = Pattern.compile("\\A\\uFEFF?---[ \\t]*\\R(.*?)\\R---[ \\t]*(?:\\R|\\z)(.*)\\z", Pattern.DOTALL);

    record Doc(String path, String blob, String name, String description, String content, int bytes) {}
    record Meta(String repo, String commit, String path, String blob, String usageScenario) {}
    record Summary(String id, int version, String description, String usageScenario) {}
    record Entry(String path, String id, String blob, int bytes, String outcome,
                 boolean otherFilesBelow, boolean nestedUnderAnotherSkill) {}

    static void check(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    static List<Doc> scan(Path dir, Set<String> files, Map<String,Object> stats) throws Exception {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(15);
        options.setNestingDepthLimit(30);
        Yaml yaml = new Yaml(new SafeConstructor(options));
        List<Doc> docs = new ArrayList<>();
        List<String> gitlinks = new ArrayList<>();
        int nativeScenario=0, assignWhen=0, dependency=0;
        try (var repo = new FileRepositoryBuilder().setGitDir(dir.toFile()).setMustExist(true).build();
             var walk = new RevWalk(repo); var tree = new TreeWalk(repo)) {
            check(REPO.equals(repo.getConfig().getString("remote","origin","url")), "Unexpected origin");
            check(COMMIT.equals(repo.resolve("refs/heads/main").name()), "Use the pinned main snapshot");
            var commit = walk.parseCommit(ObjectId.fromString(COMMIT));
            stats.put("tree",commit.getTree().name());
            tree.addTree(commit.getTree());
            tree.setRecursive(true);
            while (tree.next()) {
                String path = tree.getPathString();
                var mode = tree.getFileMode(0);
                if (mode == FileMode.GITLINK) gitlinks.add(path);
                if (mode != FileMode.REGULAR_FILE && mode != FileMode.EXECUTABLE_FILE) continue;
                files.add(path);
                if (!path.equals("SKILL.md") && !path.endsWith("/SKILL.md")) continue;
                ObjectId id = tree.getObjectId(0);
                byte[] raw = repo.open(id,Constants.OBJ_BLOB).getBytes(256 * 1024);
                try (var hash = new ObjectInserter.Formatter()) {
                    check(hash.idFor(Constants.OBJ_BLOB,raw).equals(id), "Hash mismatch " + path);
                }
                String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
                var matcher = HEADER.matcher(text);
                check(matcher.matches() && !matcher.group(2).isBlank(),"Missing header or body " + path);
                Map<?,?> header = yaml.load(matcher.group(1));
                check(header.get("name") instanceof String n && !n.isBlank()
                        && header.get("description") instanceof String d && !d.isBlank(), "Invalid metadata " + path);
                if (header.containsKey("usageScenario")) nativeScenario++;
                if (header.containsKey("assign_when")) assignWhen++;
                if (header.containsKey("dependency") || header.containsKey("dependencies")) dependency++;
                docs.add(new Doc(path,id.name(),(String)header.get("name"),(String)header.get("description"),text,raw.length));
            }
        }
        stats.put("regularFiles",files.size());
        stats.put("gitlinksNotFollowed",gitlinks);
        stats.put("skillPaths",docs.size());
        stats.put("uniqueBlobs",docs.stream().map(Doc::blob).distinct().count());
        stats.put("skillBytesByPath",docs.stream().mapToInt(Doc::bytes).sum());
        stats.put("underSkills",docs.stream().filter(d -> d.path.startsWith("skills/")).count());
        stats.put("sourceUsageScenario",nativeScenario);
        stats.put("assignWhen",assignWhen);
        stats.put("dependencyKey",dependency);
        return docs;
    }

    static List<Doc> classify(List<Doc> docs, Set<String> files, List<Entry> entries, Map<String,Object> stats) {
        var groups = docs.stream().collect(Collectors.groupingBy(Doc::name,TreeMap::new,Collectors.toList()));
        List<String> identical = new ArrayList<>(), different = new ArrayList<>();
        groups.forEach((id,g) -> {
            if (g.size()>1) (g.stream().map(Doc::blob).distinct().count()==1?identical:different).add(id);
        });
        stats.put("duplicateNamesSameBlob",identical);
        stats.put("duplicateNamesDifferentBlobs",different);
        List<Doc> ready = new ArrayList<>();
        for (var d : docs) {
            String outcome = !AgentSkills.validType(d.name) ? "RENAME"
                    : groups.get(d.name).size()>1 ? "CHOOSE_SOURCE"
                    : d.path.equals("skills/_template/SKILL.md") ? "TEMPLATE" : "DRAFT";
            String prefix = d.path.substring(0,d.path.length()-8);
            boolean other = files.stream().anyMatch(p -> p.startsWith(prefix) && !p.equals(d.path));
            boolean nested = docs.stream().anyMatch(a -> a.path.contains("/") && !a.path.equals(d.path)
                    && d.path.startsWith(a.path.substring(0,a.path.length()-8)));
            entries.add(new Entry(d.path,d.name,d.blob,d.bytes,outcome,other,nested));
            if (outcome.equals("DRAFT")) ready.add(d);
        }
        stats.put("outcome",entries.stream().collect(Collectors.groupingBy(Entry::outcome, TreeMap::new,Collectors.counting())));
        stats.put("nestedExcludingRoot",entries.stream().filter(Entry::nestedUnderAnotherSkill).count());
        stats.put("draftsWithoutOtherRegularFiles",entries.stream().filter(e -> !e.otherFilesBelow && e.outcome.equals("DRAFT")).count());
        return ready;
    }

    // This adapter supplies the proposed Git metadata and draft mapping only in the test database.
    static int stage(SkillStore store,List<Doc> ready) {
        return store.transaction(()->{
            int created=0;
            for (Doc d:ready) {
                var record = new Meta(REPO,COMMIT,d.path,d.blob,d.name.equals(SAMPLE)?SCENARIO:"");
                var existing = store.get("git-skill-meta",d.name,1,Meta.class);
                if (existing.isPresent()) {
                    check(existing.get().equals(record),"Source conflict " + d.name);
                    continue;
                }
                var item=new AgentSkills.View(d.name,1,d.name,d.name,d.description,d.content,record.usageScenario);
                var draft=new AgentSkills.Version(item,AgentSkills.Status.DRAFT,List.of());
                store.save("agent-skill",d.name,1,draft,"DRAFT");
                store.save("git-skill-meta",d.name,1,record);
                created++;
            }
            return created;
        });
    }

    record Local(String base, String token) {
        JsonNode json(String path,Object input) throws Exception {
            var builder=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(12))
                    .header("Authorization","Bearer "+token);
            if (input!=null) builder.header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(input)));
            try (var client=HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()){
                var response=client.send(builder.build(),HttpResponse.BodyHandlers.ofByteArray());
                check(response.statusCode()==200, path+" returned "+response.statusCode());
                return JSON.readTree(response.body());
            }
        }
        JsonNode call(String name,Map<String,?> input) throws Exception {
            var result=json("/mcp", Map.of("jsonrpc","2.0","id",1,"method","tools/call",
                    "params",Map.of("name",name,"arguments",input)));
            check(!result.path("result").path("isError").asBoolean(true),"MCP "+name+" failed");
            return JSON.readTree(result.at("/result/content/0/text").asText());
        }
        JsonNode python(String action,Map<String,?> input,Path outbox) throws Exception {
            var pb=new ProcessBuilder("python","-B","-X","utf8","src/main/外置angent-skill配置/run_skill.py",action);
            var env=pb.environment();
            env.put("SKILL_PLATFORM_URL",base+"/v1");
            env.put("SKILL_AGENT_TOKEN",token);
            env.put("SKILL_MEMORY_OUTBOX",outbox.toAbsolutePath().toString());
            env.put("NO_PROXY","127.0.0.1,localhost");
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            var proc=pb.start();
            try(var pipe=proc.getOutputStream()){pipe.write(JSON.writeValueAsBytes(input));}
            byte[] answer=proc.getInputStream().readAllBytes();
            if (proc.waitFor()!=0) throw new IllegalStateException(
                    "Python "+action+" failed: "+JSON.readTree(answer).path("error").asText("no receipt"));
            return JSON.readTree(answer);
        }
        Map<String,Object> read(String channel, Doc sample, Path outbox) throws Exception {
            JsonNode reply=null;
            StringBuilder content=new StringBuilder();
            int pages=0,firstBytes=0;
            String turn=null,ref=null;
            do {
                boolean begin=turn==null;
                Map<String,?> data=begin ? Map.of("delivery","PREVIEW","intent",SAMPLE,"summary","设计一个前端管理页面")
                        : Map.of("turnId",turn,"targets",List.of(Map.of("ref",ref,"cursor",reply.path("nextCursor").asInt(0))));
                reply=switch(channel){
                    case "HTTP" -> json(begin?"/v1/turns/begin":"/v1/turns/skill",data);
                    case "MCP" -> call(begin?"turn_begin":"skill_read",data);
                    case "Python" -> python(begin?"begin-turn":"read-skill",data,outbox);
                    default -> throw new IllegalArgumentException();
                };
                if(begin) {
                    turn=reply.get("turnId").asText();
                    ref=reply.at("/items/0/ref").asText();
                    check(!ref.isBlank() && !reply.has("guidance") && !reply.at("/items/0").has("content"), "Unexpected body");
                    continue;
                }
                reply=reply.at("/results/0");
                String segment=reply.path("guidance").asText("");
                check(SAMPLE.equals(reply.at("/id").asText()) && !segment.isEmpty() && ++pages<10,channel+" page error");

                content.append(segment);
            }while(!reply.path("complete").asBoolean());
            check(sample.content.contentEquals(content),channel+" content mismatch");
            return new TreeMap<>(Map.of("pages",pages,"guidanceBytesOnBegin",firstBytes,"exactBody",true));
        }
    }

    static Map<String,Object> verify(List<Doc> ready,Path outbox) throws Exception {
        var stats=new LinkedHashMap<String,Object>();
        String admin=UUID.randomUUID().toString(),reader=UUID.randomUUID().toString();
        var app=new SpringApplication(SkillApplication.class);
        try(var context = (ServletWebServerApplicationContext)app.run(
                "--spring.config.name=skill-import-isolated","--spring.main.banner-mode=off","--logging.level.root=ERROR",
                "--spring.datasource.url=jdbc:h2:mem:probe"+UUID.randomUUID(),"--spring.datasource.username=sa",
                "--spring.datasource.password=","--server.address=127.0.0.1","--server.port=0",
                "--skill-platform.memory.enabled=true","--skill-platform.mcp.server-enabled=true",
                "--skill-platform.memory.batch-size=12","--skill-platform.memory.settle-delay=600s",
                "--skill-platform.memory.schedule-ms=86400000","--skill-platform.memory.model.api-key=",
                "--skill-platform.memory.model.model-name=disabled","--skill-platform.memory.model.timeout=1s",
                "--skill-platform.memory.model.base-url=http://127.0.0.1:1",
                "--skill-platform.memory.admin-token="+admin,"--skill-platform.memory.agent-tokens="+reader)) {
            String base="http://127.0.0.1:"+context.getWebServer().getPort();
            var client = new Local(base,reader);
            var store=context.getBean(SkillStore.class);
            var skills=context.getBean(AgentSkills.class);
            
            int first=stage(store,ready),second=stage(store,ready);
            check(first==ready.size() && second==0 && skills.versions().size()==first,"Repeated draft");
            stats.put("created",first);
            stats.put("createdOnRepeat",second);
            check(skills.catalog().isEmpty(),"Draft in public list");
            for(var d:ready){
                check(store.get("agent-skill",d.name,1,AgentSkills.Version.class).orElseThrow()
                        .skill().content().equals(d.content),"Changed draft " + d.path);
                try { skills.published(d.name,1); throw new IllegalStateException("Draft readable " + d.name); }
                catch(ResponseStatusException e){check(e.getStatusCode().value()==404,"Unexpected draft status");}
            }
            stats.put("draftReadsRejected",ready.size());
            Doc sample=ready.stream().filter(d->d.name.equals(SAMPLE)).findFirst().orElseThrow();
            var meta=store.get("git-skill-meta",SAMPLE,1,Meta.class).orElseThrow();
            check(!meta.usageScenario.isBlank(),"Missing scenario");
            String key=skills.details(SAMPLE,1).reviewKey();
            check(key!=null,"Missing review key");
            new Local(base,admin).json("/v1/skill-admin/versions/"+SAMPLE+"/1/publish",Map.of("confirmed",true,"reviewer","fixture","reviewKey",key));
            check(skills.catalog().size()==1,"Unexpected published count");
            var view=skills.catalog().getFirst();
            var projection=new Summary(view.id(),view.version(),view.description(),meta.usageScenario);
            byte[] manifest=JSON.writeValueAsBytes(projection);
            var preview=JSON.readTree(manifest);
            check(preview.size()==4 && !preview.has("content") && !preview.has("guidance")
                    && SCENARIO.equals(preview.get("usageScenario").asText()),"Invalid summary projection");
            String body=view.content();
            check(sample.content.equals(body) && !body.contains(SCENARIO),"Body changed");
            stats.put("sampleId",SAMPLE);
            stats.put("sampleBlob",sample.blob);
            stats.put("sampleOriginalBytes",sample.bytes);
            stats.put("sampleLegacyViewJsonBytes",JSON.writeValueAsBytes(view).length);
            stats.put("sampleProjectedJsonBytes",manifest.length);
            stats.put("projectedKeys",List.of("id","version","description","usageScenario"));
            stats.put("sampleBodyRoundTrip",true);
            stats.put("agentDecisionTested",false);
            for(String name:List.of("HTTP","MCP","Python"))stats.put(name,client.read(name,sample,outbox));
            return stats;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=2) throw new IllegalArgumentException("Expected a bare repository and an output JSON path");
        Map<String,Object> report = new LinkedHashMap<>();
        report.put("repo",REPO);
        report.put("branch","main");
        report.put("commit",COMMIT);
        Set<String> files = new TreeSet<>();
        var docs=scan(Path.of(args[0]),files,report);
        List<Entry> entries=new ArrayList<>();
        var ready=classify(docs,files,entries,report);
        // Leave room for two SHA-256 filenames under the Windows path limit.
        report.put("inMemoryCheck",verify(ready,Files.createTempDirectory(Path.of("target").toAbsolutePath(),"sp-")));
        System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
        report.put("entries",entries);
        JSON.writerWithDefaultPrettyPrinter().writeValue(Path.of(args[1]).toFile(),report);
    }
}
