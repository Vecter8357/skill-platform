package com.melon.skill.memory;

import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.melon.skill.support.Checks.require;

/** 只读裸仓库的固定 tree，不检出、不执行脚本、不展开链接。 */
@Component
class GitSource {
    record Request(String url,String branch,String directory) {}
    record Document(String path,String blob,String name,String description,String suggestion,
                    String dependencies,List<String> required,List<String> references,String content,String error) {}
    record Snapshot(String url,String branch,String commit,List<Document> documents,Map<String,String> files,Map<String,String> assets,int skippedPaths) {}
    static final int ASSET_BUDGET=12*1024*1024;
    private static final Pattern HEADER=Pattern.compile("\\A\\uFEFF?---[ \\t]*\\R(.*?)\\R---[ \\t]*(?:\\R|\\z)(.*)\\z",Pattern.DOTALL);
    private final Set<String> hosts;
    private final String privateRepo, username, token, caFile;

    GitSource(@Value("${skill-platform.git.allowed-hosts:github.com}") String hosts,
              @Value("${skill-platform.git.private-repository:}") String privateRepo,
              @Value("${skill-platform.git.private-user:x-access-token}") String username,
              @Value("${skill-platform.git.private-token:}") String token,
              @Value("${skill-platform.git.ca-file:}") String caFile) {
        this.privateRepo=privateRepo;
        this.username=username;
        this.token=token;
        this.caFile=caFile;
        this.hosts=new HashSet<>(Arrays.asList(hosts.toLowerCase(Locale.ROOT).split("\\s*,\\s*")));
    }

    Request normalize(Request request) {
        require(request!=null && request.url()!=null,"需要 HTTPS 仓库地址");
        var uri=URI.create(request.url().strip());
        require("https".equals(uri.getScheme()) && uri.getHost()!=null && hosts.contains(uri.getRawAuthority().toLowerCase(Locale.ROOT))
                && uri.getRawUserInfo()==null && uri.getRawQuery()==null && uri.getRawFragment()==null
                && uri.getRawPath().matches("(?:/[a-zA-Z0-9_][a-zA-Z0-9_.-]*){2,}"),"仅允许受信任的 HTTPS Git 仓库，地址不能包含凭据");
        String url="https://"+uri.getRawAuthority().toLowerCase(Locale.ROOT)+uri.getRawPath();
        String branch=Objects.toString(request.branch(),"").strip();
        if(branch.isEmpty()) branch="main";
        require(branch.matches("[a-zA-Z0-9_][a-zA-Z0-9._/-]{0,179}") && Repository.isValidRefName("refs/heads/"+branch),"分支名无效");
        String dir=Objects.toString(request.directory(),"").strip().replaceFirst("/+$","");
        require(dir.isEmpty() || safePath(dir),"子目录必须是仓库内相对路径");
        return new Request(url.endsWith(".git")?url:url+".git",branch,dir);
    }

    static boolean safePath(String path) {
        return path.length()<=1024 && !path.contains("\\") && !path.contains(":")
                && path.chars().noneMatch(Character::isISOControl)
                && Arrays.stream(path.split("/",-1)).noneMatch(v->v.isBlank() || v.equals(".") || v.equals("..") || v.equalsIgnoreCase(".git"));
    }

    synchronized Snapshot fetch(Request request) {
        var source=normalize(request);
        Path temp=null;
        try {
            temp=Files.createTempDirectory("skill-source-");
            var pb=new ProcessBuilder("git","-c","credential.helper=","-c","http.followRedirects=false",
                    "-c","protocol.allow=never","-c","protocol.https.allow=always",
                    "clone","--bare","--no-tags","--single-branch","--depth=1","--filter=blob:limit=64k",
                    "--branch",source.branch(),"--",source.url(),"objects.git");
            pb.directory(temp.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            var env=pb.environment();
            env.keySet().removeIf(k->k.toUpperCase(Locale.ROOT).startsWith("SKILL_"));
            env.keySet().removeIf(k -> k.toUpperCase(Locale.ROOT).startsWith("GIT_") || k.equalsIgnoreCase("SSH_ASKPASS"));
            env.put("GIT_CONFIG_GLOBAL",temp.resolve("empty.gitconfig").toString());
            env.put("GIT_CONFIG_NOSYSTEM","1");
            env.put("GIT_TERMINAL_PROMPT","0");
            env.put("GIT_ALLOW_PROTOCOL","https");
            if (!caFile.isBlank()) env.put("GIT_SSL_CAINFO",caFile);
            // 凭据只对部署方明确指定的完整仓库 URL 生效，不传入命令行或保存到 origin。
            if (source.url().equals(privateRepo) && !token.isBlank()) {
                String basic=Base64.getEncoder().encodeToString((username+":"+token).getBytes(StandardCharsets.UTF_8));
                env.put("GIT_CONFIG_COUNT","1");
                env.put("GIT_CONFIG_KEY_0","http."+source.url()+".extraHeader");
                env.put("GIT_CONFIG_VALUE_0","Authorization: Basic "+basic);
            }
            var process=pb.start();
            try {
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(90);
                while(!process.waitFor(500,TimeUnit.MILLISECONDS)) {
                    if(System.nanoTime()>deadline || size(temp)>128L*1024*1024) throw new IOException();
                }
                if(process.exitValue()!=0 || size(temp)>128L*1024*1024) throw new IOException();
            } finally {
                if(process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            }
            return read(temp.resolve("objects.git"),source);
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failed();
        } catch(IOException | UncheckedIOException ex) {
            throw failed();
        } finally {
            if(temp!=null) {
                try(var paths=Files.walk(temp)) {
                    for(var path:paths.sorted(Comparator.reverseOrder()).toList()) deleteTemporaryEntry(path);
                } catch(IOException e) {
                    org.slf4j.LoggerFactory.getLogger(GitSource.class).warn("临时 Git 对象清理失败 {}",temp);
                }
            }
        }
    }

    // Windows Git 将对象包标为只读。仅对本次拉取的普通文件移除只读属性，不跟随链接。
    static void deleteTemporaryEntry(Path path) throws IOException {
        try {
            Files.deleteIfExists(path);
        } catch (AccessDeniedException denied) {
            var dos=Files.getFileAttributeView(path,DosFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
            if (dos==null || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)
                    || !dos.readAttributes().isReadOnly()) throw denied;
            dos.setReadOnly(false);
            Files.deleteIfExists(path);
        }
    }

    private static long size(Path dir) throws IOException {
        try(var paths=Files.walk(dir)) {
            return paths.filter(Files::isRegularFile).mapToLong(p->p.toFile().length()).sum();
        }
    }

    private static ResponseStatusException failed() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY,"拉取失败，请核对地址、分支、凭据、Git 安装与仓库大小限制");
    }

    Snapshot read(Path bare,Request source) throws IOException {
        var files=new LinkedHashMap<String,String>();
        var docs=new ArrayList<Document>();
        int bytes=0,skipped=0;
        try(var repo=new FileRepositoryBuilder().setGitDir(bare.toFile()).setMustExist(true).build();
            var walk=new RevWalk(repo);var tree=new TreeWalk(repo)) {
            var ref=repo.resolve("refs/heads/"+source.branch());
            require(ref!=null,"分支不存在");
            var commit=walk.parseCommit(ref);
            tree.addTree(commit.getTree());
            tree.setRecursive(true);
            while(tree.next()) {
                String path=tree.getPathString();
                var mode=tree.getFileMode(0);
                if(mode!=FileMode.REGULAR_FILE && mode!=FileMode.EXECUTABLE_FILE) continue;
                if(!source.directory().isEmpty() && !path.startsWith(source.directory()+"/")) continue;
                if(!safePath(path)) { skipped++; continue; }
                var id=tree.getObjectId(0);
                require(files.size()<25000,"子目录文件数超过 25000");
                files.put(path,id.name());
                if(!path.equals("SKILL.md") && !path.endsWith("/SKILL.md")) continue;
                require(docs.size()<500,"一次最多扫描 500 个入口，请指定子目录");
                var doc=parse(repo,path,id);
                bytes+=doc.content().length();
                require(bytes<=8*1024*1024,"入口总量过大，请指定子目录");
                docs.add(doc);
            }
            var assets=new LinkedHashMap<String,String>();
            int assetBytes=0;
            for(var file:files.entrySet()) {
                String name=file.getKey();
                if (name.endsWith("SKILL.md") || !name.matches("(?i).+\\.(md|txt|json|ya?ml|csv|py|sh|js|ts|css|html|xml|toml)$")
                        || ("/"+name).contains("/.") || assets.containsKey(file.getValue())) continue;
                try {
                    byte[] raw=repo.open(ObjectId.fromString(file.getValue()),Constants.OBJ_BLOB).getBytes(65535);
                    if (raw.length==0 || assetBytes+raw.length>ASSET_BUDGET) continue;
                    String value=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
                    if (value.indexOf(0)>=0) continue;
                    assets.put(file.getValue(),value);
                    assetBytes+=raw.length;
                } catch(org.eclipse.jgit.errors.MissingObjectException | org.eclipse.jgit.errors.LargeObjectException |
                        java.nio.charset.CharacterCodingException ignored) {
                    // 非文本、过大或部分克隆缺失的文件不能打包。
                }
            }
            return new Snapshot(source.url(),source.branch(),commit.getId().name(),List.copyOf(docs),
                    Map.copyOf(files),Map.copyOf(assets),skipped);
        }
    }

    private static Document parse(Repository repo,String path,ObjectId id) {
        try {
            var raw=repo.open(id,Constants.OBJ_BLOB).getBytes(65535);
            var text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
            var matcher=HEADER.matcher(text);
            require(matcher.matches() && !matcher.group(2).isBlank(),"缺少文件头或正文");
            var options=new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(0);
            options.setNestingDepthLimit(20);
            var yaml=new Yaml(new SafeConstructor(options));
            Map<?,?> meta=yaml.load(matcher.group(1));
            String name=(String)meta.get("name"), description=(String)meta.get("description");
            require(!name.isBlank() && name.length()<=180 && !description.isBlank() && description.length()<=4096,"文件头无效");
            String suggestion=meta.get("assign_when") instanceof String hint && !hint.isBlank() ? hint.strip() : description.strip();
            if(suggestion.length()>2000) {
                int end=Character.isHighSurrogate(suggestion.charAt(1999)) ? 1999 : 2000;
                suggestion=suggestion.substring(0,end).stripTrailing();
            }
            String deps=Objects.toString(meta.get("dependency"),"")+" "+Objects.toString(meta.get("dependencies"),"");
            var required=new LinkedHashSet<String>();
            if(meta.containsKey("required_files")) {
                require(meta.get("required_files") instanceof List<?>,"required_files 需要数组");
                for(var file:(List<?>)meta.get("required_files")) {
                    require(file instanceof String,"required_files 中存在非文本条目");
                    String relative=((String)file).strip().replaceFirst("^\\./","");
                    require(safePath(relative),"required_files 需要文件相对路径，收到 "+relative);
                    required.add(relative);
                }
            }
            var links=Pattern.compile("\\]\\((?:\\./)?((?:references|scripts|assets)/[^)#?\\s]+)").matcher(matcher.group(2));
            var references=new LinkedHashSet<String>();
            while(links.find()) {
                String ref=links.group(1);
                // Markdown 只提供候选引用，目录、越界路径及片段都不作为必要文件。
                if(safePath(ref) && !required.contains(ref)) references.add(ref);
            }
            return new Document(path,id.name(),name,description,suggestion,deps.strip(),List.copyOf(required),
                    List.copyOf(references),text,null);
        } catch(IOException | RuntimeException invalid) {
            String reason=invalid instanceof IllegalArgumentException && invalid.getMessage()!=null
                    && invalid.getMessage().startsWith("required_files") ? invalid.getMessage() : "入口缺失、超出 64 KiB 或 YAML / UTF-8 无效";
            return new Document(path,id.name(),"","","","",List.of(),List.of(),"",reason);
        }
    }
}
