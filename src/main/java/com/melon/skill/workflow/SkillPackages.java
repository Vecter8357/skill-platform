package com.melon.skill.workflow;

import com.melon.skill.config.SkillSettings;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.workflow.SkillGraph.*;
import static com.melon.skill.workflow.SkillModels.*;
/**
 * Skill 包管理服务，负责导出、签名、校验和导入技能归档。
 */

@Service
final class SkillPackages {
    private static final int MAX_ZIP = 4 * 1024 * 1024;
    private static final int MAX_EXPANDED = 8 * 1024 * 1024;
    private final SkillStore store;
    private final SkillRegistry registry;
    private final SkillSettings settings;
    private SigningKeys keys;

    SkillPackages(SkillStore store, SkillRegistry registry, SkillSettings settings) {
        this.store = store;
        this.registry = registry;
        this.settings = settings;
    }

    @PostConstruct
    void initialize() {
        keys = store.transaction(() -> store.get("settings", "signing", 0, SigningKeys.class).orElseGet(() -> {
            try {
                var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                var generated = new SigningKeys(encode(pair.getPublic().getEncoded()), encode(pair.getPrivate().getEncoded()));
                store.save("settings", "signing", 0, generated);
                return generated;
            } catch (GeneralSecurityException failure) {
                throw new IllegalStateException("无法创建导出签名密钥", failure);
            }
        }));
    }

    PublicSigningKey publicKey() {
        return new PublicSigningKey(Digests.sha256(decode(keys.publicKey())), keys.publicKey());
    }

    byte[] export(Ref ref) {
        Definition root = registry.activeDefinition(ref);
        var inspection = registry.inspect(root, registry::activeDefinition, false);
        Map<String, byte[]> files = content(root, inspection);
        Map<String, String> hashes = new TreeMap<>();
        files.forEach((name, bytes) -> hashes.put(name, Digests.sha256(bytes)));
        byte[] manifest = store.bytes(new Manifest(1, root.id(), root.version(), publicKey().keyId(), hashes));
        try {
            byte[] signature = sign(manifest);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
                add(zip, root.id(), "manifest.json", manifest);
                add(zip, root.id(), "manifest.sig", encode(signature).getBytes(StandardCharsets.US_ASCII));
                for (var file : files.entrySet()) add(zip, root.id(), file.getKey(), file.getValue());
            }
            require(buffer.size() <= MAX_ZIP, "导出包超过大小限制");
            return buffer.toByteArray();
        } catch (IOException | GeneralSecurityException error) {
            throw new IllegalStateException("无法签名或导出 Skill", error);
        }
    }

    ImportResult importZip(byte[] bytes) {
        Archive archive = unpack(bytes);
        Map<String, byte[]> members = archive.members();
        byte[] manifestBytes = members.remove("manifest.json");
        byte[] signature = members.remove("manifest.sig");
        require(manifestBytes != null && signature != null && signature.length <= 256, "缺少清单或签名");
        Manifest manifest = store.read(manifestBytes, Manifest.class);
        require(manifest != null && manifest.format() == 1 && archive.root().equals(manifest.id())
                && manifest.version() > 0 && manifest.files() != null, "包格式或版本无效");
        // 解析流程定义前先校验签名与每个归档成员的摘要。
        verify(manifest, manifestBytes, signature);
        require(manifest.files().keySet().equals(members.keySet()), "文件与签名清单不一致");
        members.forEach((name, data) -> require(Digests.sha256(data).equals(manifest.files().get(name)), "文件摘要校验失败"));
        require(members.keySet().containsAll(List.of("assets/trigger.json", "assets/workflow.json",
                "assets/input.schema.json", "assets/output.schema.json")), "缺少必需的流程文件");
        Trigger trigger = store.read(members.get("assets/trigger.json"), Trigger.class);
        require(trigger != null, "触发定义无效");
        Definition root = new Definition(manifest.id(), manifest.version(), trigger.intent(),
                store.read(members.get("assets/input.schema.json"), com.fasterxml.jackson.databind.JsonNode.class),
                store.read(members.get("assets/output.schema.json"), com.fasterxml.jackson.databind.JsonNode.class),
                store.read(members.get("assets/workflow.json"), Workflow.class));
        Ref rootRef = new Ref(root.id(), root.version());
        Map<Ref, Definition> definitions = new LinkedHashMap<>();
        definitions.put(rootRef, root);
        for (var file : members.entrySet()) {
            if (file.getKey().startsWith("assets/subflows/")) {
                Definition child = store.read(file.getValue(), Definition.class);
                require(child != null && file.getKey().equals(childFile(child)), "子流程文件名与定义不一致");
                require(definitions.putIfAbsent(new Ref(child.id(), child.version()), child) == null, "包内存在重复流程版本");
            }
        }
        var inspection = registry.inspect(root, ref -> {
            Definition definition = definitions.get(ref);
            require(definition != null, "包缺少固定版本的子流程");
            return definition;
        }, false);
        Map<String, byte[]> expected = content(root, inspection);
        require(expected.keySet().equals(members.keySet()), "包包含无法识别或未引用的文件");
        for (String name : List.of("assets/policy.json", "assets/dependencies.lock.json")) {
            var actualJson = store.read(members.get(name), com.fasterxml.jackson.databind.JsonNode.class);
            var expectedJson = store.read(expected.get(name), com.fasterxml.jackson.databind.JsonNode.class);
            require(expectedJson.equals(actualJson), "策略或能力锁与 DAG 定义不一致");
        }

        int created = store.transaction(() -> {
            int count = 0;
            for (var entry : definitions.entrySet()) {
                Ref ref = entry.getKey();
                Definition definition = entry.getValue();
                var existing = store.get("version", ref.id(), ref.version(), Version.class);
                if (existing.isPresent()) {
                    var left = store.read(store.bytes(existing.get().definition()), com.fasterxml.jackson.databind.JsonNode.class);
                    var right = store.read(store.bytes(definition), com.fasterxml.jackson.databind.JsonNode.class);
                    require(left.equals(right), "同一 Skill 版本存在不同内容");
                } else {
                    registry.save(definition, Status.DRAFT);
                    count++;
                }
            }
            return count;
        });
        return new ImportResult(rootRef, created, new ArrayList<>(definitions.keySet()));
    }

    private Map<String, byte[]> content(Definition root, SkillRegistry.Inspection inspection) {
        Map<String, byte[]> files = new TreeMap<>();
        String markdown = """
                ---
                name: %s
                description: Run the approved Skill Platform workflow for %s.
                compatibility: Requires Skill Platform and the capability bindings declared in the package.
                ---
                # %s

                Invoke the published version %d through Skill Platform with validated inputs.
                Consult the packaged input schema and dependency lock before running.
                Use the platform approval flow for any operation that changes or sends data.
                """.formatted(root.id(), root.intent(), root.intent(), root.version());
        files.put("SKILL.md", markdown.getBytes(StandardCharsets.UTF_8));
        files.put("assets/workflow.json", store.bytes(root.workflow()));
        files.put("assets/trigger.json", store.bytes(new Trigger(root.intent())));
        files.put("assets/input.schema.json", store.bytes(root.inputSchema()));
        files.put("assets/output.schema.json", store.bytes(root.outputSchema()));
        files.put("assets/policy.json", store.bytes(Map.of("readOnly", inspection.readOnly(),
                "requiresApprovalForEffects", true, "maxDepth", SkillRegistry.MAX_DEPTH)));
        List<SkillRegistry.Permission> dependencies = inspection.permissions().stream()
                .sorted(Comparator.comparing(SkillRegistry.Permission::capability)
                        .thenComparingInt(SkillRegistry.Permission::version).thenComparing(SkillRegistry.Permission::effect)).toList();
        files.put("assets/dependencies.lock.json", store.bytes(dependencies));
        inspection.closure().values().stream().filter(item -> !item.equals(root))
                .forEach(item -> files.put(childFile(item), store.bytes(item)));
        return files;
    }

    private static String childFile(Definition definition) {
        return "assets/subflows/" + definition.id() + "-v" + definition.version() + ".json";
    }

    private Archive unpack(byte[] input) {
        require(input != null && input.length > 0 && input.length <= MAX_ZIP, "ZIP 文件大小无效");
        Map<String, byte[]> members = new LinkedHashMap<>();
        String root = null;
        int total = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(input))) {
            ZipEntry entry;
            int entries = 0;
            while ((entry = zip.getNextEntry()) != null) {
                require(++entries <= 112, "ZIP 条目过多");
                String name = entry.getName();
                require(name.matches("[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*/?")
                        && Arrays.stream(name.split("/")).noneMatch(part -> part.equals(".") || part.equals("..")), "ZIP 路径无效");
                int slash = name.indexOf('/');
                require(slash > 0, "ZIP 必须包含单一 Skill 根目录");
                String directory = name.substring(0, slash);
                slug(directory);
                if (root == null) root = directory;
                require(root.equals(directory), "ZIP 含多个根目录");
                if (entry.isDirectory()) {
                    require(zip.read() == -1, "ZIP 目录项包含数据");
                    continue;
                }
                byte[] data = zip.readNBytes(MAX_EXPANDED - total + 1);
                total += data.length;
                require(total <= MAX_EXPANDED && members.putIfAbsent(name.substring(slash + 1), data) == null,
                        "ZIP 展开大小超限或包含重复文件");
            }
        } catch (IOException error) {
            throw new IllegalArgumentException("ZIP 内容无法读取");
        }
        require(root != null && !members.isEmpty(), "ZIP 内容为空");
        return new Archive(root, members);
    }

    private byte[] sign(byte[] manifest) throws GeneralSecurityException {
        PrivateKey key = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(decode(keys.privateKey())));
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(key);
        signature.update(manifest);
        return signature.sign();
    }

    private void verify(Manifest manifest, byte[] content, byte[] encodedSignature) {
        String base64Key = publicKey().keyId().equals(manifest.keyId())
                ? keys.publicKey() : settings.trustedKeys().get(manifest.keyId() == null ? "" : manifest.keyId());
        require(base64Key != null, "ZIP 签名发布者未被信任");
        try {
            byte[] bytes = decode(base64Key);
            require(Digests.sha256(bytes).equals(manifest.keyId()), "受信公钥与签名标识不一致");
            PublicKey publicKey = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(bytes));
            Signature signature = Signature.getInstance("Ed25519");
            signature.initVerify(publicKey);
            signature.update(content);
            require(signature.verify(decode(new String(encodedSignature, StandardCharsets.US_ASCII))), "ZIP 签名无效");
        } catch (GeneralSecurityException error) {
            throw new IllegalArgumentException("ZIP 签名无法验证");
        }
    }

    private static void add(ZipOutputStream zip, String root, String name, byte[] data) throws IOException {
        ZipEntry entry = new ZipEntry(root + "/" + name);
        entry.setTime(0);
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }

    private static String encode(byte[] value) { return Base64.getEncoder().encodeToString(value); }
    private static byte[] decode(String value) { return Base64.getDecoder().decode(value); }

    record PublicSigningKey(String keyId, String publicKey) {}
    record SigningKeys(String publicKey, String privateKey) {}
    record Manifest(int format, String id, int version, String keyId, Map<String, String> files) {}
    record Trigger(String intent) {}
    record Archive(String root, Map<String, byte[]> members) {}
    record ImportResult(Ref skill, int created, List<Ref> included) {}
}
