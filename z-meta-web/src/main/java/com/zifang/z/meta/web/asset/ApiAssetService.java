package com.zifang.z.meta.web.asset;

import com.zifang.z.meta.core.openapi.OpenApiDocumentGenerator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 跨仓 OpenAPI 资产感知与归纳。
 *
 * <p>三类发现来源合并去重：</p>
 * <ul>
 *   <li>本进程：直接调用 {@link OpenApiDocumentGenerator#generate()}，不绕 HTTP；</li>
 *   <li>显式配置：{@code z.meta.assets.repos}（裸 URL 或 name=URL）；</li>
 *   <li>命名中心：从 Z-Config 命名面拉已注册服务与健康实例，逐个抓取 OpenAPI 文档。</li>
 * </ul>
 *
 * <p>目标仓的首选文档路径是 {@code /api/meta/openapi.json}；404 时回退 Swagger 常见路径
 * {@code /v3/api-docs}、{@code /v2/api-docs}。抓取失败不会中断整体归纳，失败原因记在仓库条目里。
 * 聚合结果带短 TTL 缓存，支持强制刷新。</p>
 */
@Service
@ConditionalOnProperty(prefix = "z.meta.assets", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ApiAssetService {

    private static final List<String> HTTP_METHODS = Arrays.asList(
            "get", "post", "put", "delete", "patch", "head", "options", "trace");

    private final ApiAssetProperties props;
    private final Environment environment;
    private final ObjectProvider<OpenApiDocumentGenerator> generatorProvider;
    private final RestClient restClient;

    private final Object refreshLock = new Object();
    private volatile Snapshot cached;
    private volatile long cachedAt;

    public ApiAssetService(ApiAssetProperties props,
                           Environment environment,
                           ObjectProvider<OpenApiDocumentGenerator> generatorProvider) {
        this.props = props;
        this.environment = environment;
        this.generatorProvider = generatorProvider;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(props.getConnectTimeoutMs());
        factory.setReadTimeout(props.getReadTimeoutMs());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public ApiAssetModels.Overview overview() {
        return snapshot(false).overview;
    }

    public List<ApiAssetModels.RepoAsset> repos() {
        return snapshot(false).overview.getRepos();
    }

    public ApiAssetModels.Overview refresh() {
        return snapshot(true).overview;
    }

    public List<ApiAssetModels.EndpointAsset> endpoints(String repo, String method, String tag, String keyword) {
        String r = trim(repo);
        String m = trim(method).toUpperCase();
        String t = trim(tag);
        String kw = trim(keyword).toLowerCase();
        List<ApiAssetModels.EndpointAsset> out = new ArrayList<>();
        for (ApiAssetModels.EndpointAsset e : snapshot(false).endpoints) {
            if (!r.isEmpty() && !r.equals(e.getRepo())) continue;
            if (!m.isEmpty() && !m.equals(e.getMethod())) continue;
            if (!t.isEmpty() && (e.getTags() == null || !e.getTags().contains(t))) continue;
            if (!kw.isEmpty()) {
                String hay = (e.getRepo() + " " + e.getPath() + " " + nullToEmpty(e.getSummary()) + " "
                        + nullToEmpty(e.getDescription()) + " " + nullToEmpty(e.getOperationId()) + " "
                        + nullToEmpty(e.getOperationType()) + " " + String.join(" ", e.getTags() == null ? Collections.emptyList() : e.getTags()))
                        .toLowerCase();
                if (!hay.contains(kw)) continue;
            }
            out.add(e);
        }
        return out;
    }

    public List<ApiAssetModels.ModelAsset> models(String repo, String keyword) {
        String r = trim(repo);
        String kw = trim(keyword).toLowerCase();
        List<ApiAssetModels.ModelAsset> out = new ArrayList<>();
        for (ApiAssetModels.ModelAsset m : snapshot(false).models) {
            if (!r.isEmpty() && !r.equals(m.getRepo())) continue;
            if (!kw.isEmpty()) {
                String hay = (m.getRepo() + " " + m.getCode() + " " + nullToEmpty(m.getName()) + " "
                        + nullToEmpty(m.getModule()) + " " + nullToEmpty(m.getDescription())).toLowerCase();
                if (!hay.contains(kw)) continue;
            }
            out.add(m);
        }
        return out;
    }

    private Snapshot snapshot(boolean force) {
        long now = System.currentTimeMillis();
        long ttlMs = Math.max(0, props.getCacheTtlSeconds()) * 1000L;
        Snapshot value = cached;
        if (!force && value != null && now - cachedAt < ttlMs) {
            return value;
        }
        synchronized (refreshLock) {
            now = System.currentTimeMillis();
            if (!force && cached != null && now - cachedAt < ttlMs) {
                return cached;
            }
            Snapshot fresh = buildSnapshot();
            cached = fresh;
            cachedAt = System.currentTimeMillis();
            return fresh;
        }
    }

    private Snapshot buildSnapshot() {
        ApiAssetModels.DiscoveryInfo discovery = new ApiAssetModels.DiscoveryInfo();
        discovery.setConfiguredRepoCount(props.getRepos().size());
        discovery.setIncludeSelf(props.isIncludeSelf());

        List<Target> targets = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        if (props.isIncludeSelf()) {
            Target self = new Target();
            self.name = selfName();
            self.baseUrl = localBaseUrl();
            self.source = "self";
            self.self = true;
            self.specUrl = self.baseUrl + normalizePath(props.getOpenapiPath());
            self.autoName = false;
            targets.add(self);
            keys.add("self");
            keys.add(normalizeUrlKey(self.baseUrl));
        }
        for (String entry : props.getRepos()) {
            addExplicitTarget(entry, targets, keys);
        }
        if (props.isNamingEnabled()) {
            discoverFromNaming(targets, keys, discovery);
        } else {
            discovery.setNamingEnabled(false);
        }

        List<ParsedRepo> parsed = targets.parallelStream()
                .map(this::fetchRepo)
                .collect(Collectors.toList());

        List<ApiAssetModels.RepoAsset> repos = new ArrayList<>();
        List<ApiAssetModels.EndpointAsset> endpoints = new ArrayList<>();
        List<ApiAssetModels.ModelAsset> models = new ArrayList<>();
        for (ParsedRepo pr : parsed) {
            repos.add(pr.repo);
            endpoints.addAll(pr.endpoints);
            models.addAll(pr.models);
        }

        ApiAssetModels.Overview overview = new ApiAssetModels.Overview();
        overview.setGeneratedAt(Instant.now().toString());
        overview.setDiscovery(discovery);
        overview.setRepos(repos);

        ApiAssetModels.Summary summary = new ApiAssetModels.Summary();
        summary.setRepoCount(repos.size());
        int ok = 0;
        int failed = 0;
        int causes = 0;
        int bizMethods = 0;
        for (ApiAssetModels.RepoAsset r : repos) {
            if ("ok".equals(r.getStatus())) ok++;
            else failed++;
            causes += r.getCauseCount();
            bizMethods += r.getBizMethodCount();
        }
        summary.setOkRepoCount(ok);
        summary.setFailedRepoCount(failed);
        summary.setCauseCount(causes);
        summary.setBizMethodCount(bizMethods);

        Map<String, Integer> methods = new LinkedHashMap<>();
        for (String m : HTTP_METHODS) methods.put(m.toUpperCase(), 0);
        Set<String> uniquePaths = new LinkedHashSet<>();
        Set<String> uniqueTags = new LinkedHashSet<>();
        Map<String, TagStatBuilder> tagBuilders = new LinkedHashMap<>();
        for (ApiAssetModels.EndpointAsset e : endpoints) {
            methods.merge(e.getMethod(), 1, Integer::sum);
            uniquePaths.add(e.getPath());
            List<String> tags = e.getTags() == null ? Collections.emptyList() : e.getTags();
            for (String t : tags) {
                uniqueTags.add(t);
                TagStatBuilder tb = tagBuilders.computeIfAbsent(t, TagStatBuilder::new);
                tb.count++;
                tb.repos.add(e.getRepo());
            }
        }
        summary.setEndpointCount(endpoints.size());
        summary.setUniquePathCount(uniquePaths.size());
        summary.setTagCount(uniqueTags.size());
        summary.setModelCount(models.size());

        Map<String, Set<String>> modelRepos = new LinkedHashMap<>();
        for (ApiAssetModels.ModelAsset m : models) {
            modelRepos.computeIfAbsent(m.getCode(), k -> new LinkedHashSet<>()).add(m.getRepo());
        }
        int shared = 0;
        for (Set<String> set : modelRepos.values()) {
            if (set.size() > 1) shared++;
        }
        summary.setUniqueModelCount(modelRepos.size());
        summary.setSharedModelCount(shared);
        for (ApiAssetModels.ModelAsset m : models) {
            Set<String> set = modelRepos.getOrDefault(m.getCode(), Collections.emptySet());
            m.setSharedRepoCount(set.size());
            m.setSharedRepos(new ArrayList<>(set));
        }

        List<ApiAssetModels.TagStat> tagStats = new ArrayList<>();
        for (TagStatBuilder tb : tagBuilders.values()) {
            ApiAssetModels.TagStat ts = new ApiAssetModels.TagStat();
            ts.setName(tb.name);
            ts.setCount(tb.count);
            ts.setRepos(new ArrayList<>(tb.repos));
            ts.setRepoCount(tb.repos.size());
            tagStats.add(ts);
        }
        tagStats.sort(Comparator.comparingInt(ApiAssetModels.TagStat::getCount).reversed()
                .thenComparing(ApiAssetModels.TagStat::getName));

        overview.setSummary(summary);
        overview.setMethods(methods);
        overview.setTags(tagStats);
        return new Snapshot(overview, endpoints, models);
    }

    private void addExplicitTarget(String entry, List<Target> targets, Set<String> keys) {
        if (entry == null || entry.trim().isEmpty()) return;
        String raw = entry.trim();
        String name = null;
        int eq = raw.indexOf('=');
        if (eq > 0 && !raw.startsWith("http://") && !raw.startsWith("https://")) {
            name = raw.substring(0, eq).trim();
            raw = raw.substring(eq + 1).trim();
        }
        if (raw.isEmpty()) return;
        String normalized = stripTrailingSlash(raw);
        Target t = new Target();
        t.source = "config";
        t.autoName = name == null || name.isEmpty();
        t.name = t.autoName ? hostLabel(normalized) : name;
        if (normalized.endsWith(".json") || normalized.contains("/api/meta/openapi.json")) {
            t.directSpecUrl = normalized;
            int idx = normalized.indexOf("/api/meta/");
            t.baseUrl = idx > 0 ? normalized.substring(0, idx) : normalized;
            t.specUrl = normalized;
        } else {
            t.baseUrl = normalized;
        }
        if (keys.add(normalizeUrlKey(t.baseUrl))) {
            targets.add(t);
        }
    }

    private void discoverFromNaming(List<Target> targets, Set<String> keys, ApiAssetModels.DiscoveryInfo discovery) {
        List<String> addrs = namingServerAddrs();
        if (addrs.isEmpty()) {
            discovery.setNamingEnabled(false);
            discovery.setNamingServerAddr("");
            return;
        }
        discovery.setNamingEnabled(true);
        discovery.setNamingServerAddr(String.join(",", addrs));
        Exception last = null;
        for (String addr : addrs) {
            try {
                discoverFromNamingAddr(addr, targets, keys);
                discovery.setNamingFailed(false);
                discovery.setNamingError("");
                return;
            } catch (Exception e) {
                last = e;
            }
        }
        discovery.setNamingFailed(true);
        discovery.setNamingError(shortError(last));
    }

    private void discoverFromNamingAddr(String addr, List<Target> targets, Set<String> keys) {
        Pattern pattern = null;
        if (!trim(props.getNamingServicePattern()).isEmpty()) {
            pattern = Pattern.compile(props.getNamingServicePattern().trim());
        }
        Map<String, Object> resp = namingGet(addr + "/api/naming/listServices", null).body(Map.class);
        List<Object> services = dataList(resp);
        String defaultNamespace = !trim(props.getNamingNamespace()).isEmpty()
                ? props.getNamingNamespace().trim()
                : trim(environment.getProperty("z.config.namespace"));
        String defaultGroup = !trim(props.getNamingGroup()).isEmpty()
                ? props.getNamingGroup().trim() : "DEFAULT_GROUP";

        for (Object svcObj : services) {
            Map<String, Object> svc = mapOf(svcObj);
            String serviceName = trim(str(svc.get("serviceName")));
            if (serviceName.isEmpty()) continue;
            if (pattern != null && !pattern.matcher(serviceName).find()) continue;
            String group = trim(str(svc.get("group")));
            if (group.isEmpty()) group = defaultGroup;
            String namespace = trim(str(svc.get("namespace")));
            if (namespace.isEmpty()) namespace = defaultNamespace;

            Map<String, Object> chosen = null;
            String queryError = null;
            try {
                UriComponentsBuilder b = UriComponentsBuilder.fromUriString(addr + "/api/naming/getAllInstances")
                        .queryParam("serviceName", serviceName);
                if (!group.isEmpty()) b.queryParam("group", group);
                if (!namespace.isEmpty()) b.queryParam("namespace", namespace);
                Map<String, Object> instResp = namingGet(null, b.build().encode().toUri()).body(Map.class);
                List<Object> instances = dataList(instResp);
                for (Object instObj : instances) {
                    Map<String, Object> inst = mapOf(instObj);
                    String ip = trim(str(inst.get("ip")));
                    String port = numberString(inst.get("port"));
                    if (ip.isEmpty() || port.isEmpty()) continue;
                    boolean enabled = !inst.containsKey("enabled") || bool(inst.get("enabled"));
                    if (!enabled) continue;
                    boolean healthy = !inst.containsKey("healthy") || bool(inst.get("healthy"));
                    if (healthy) {
                        chosen = inst;
                        break;
                    }
                    if (chosen == null) chosen = inst;
                }
            } catch (Exception e) {
                queryError = shortError(e);
            }

            Target t = new Target();
            t.name = serviceName;
            t.source = "naming";
            t.autoName = false;
            if (chosen == null) {
                t.baseUrl = "";
                t.preError = queryError != null ? "查询命名实例失败：" + queryError : "命名中心无可用实例";
                String key = "naming-missing:" + serviceName;
                if (keys.add(key)) targets.add(t);
                continue;
            }
            t.baseUrl = stripTrailingSlash("http://" + str(chosen.get("ip")) + ":" + numberString(chosen.get("port")));
            if (keys.add(normalizeUrlKey(t.baseUrl))) targets.add(t);
        }
    }

    private RestClient.ResponseSpec namingGet(String url, URI uri) {
        RestClient.RequestHeadersSpec<?> req = uri == null
                ? restClient.get().uri(URI.create(url))
                : restClient.get().uri(uri);
        String token = namingInternalToken();
        if (!token.isEmpty()) {
            req = req.header("X-Z-Internal-Token", token);
        }
        return req.accept(MediaType.APPLICATION_JSON).retrieve();
    }

    private String namingInternalToken() {
        String token = trim(props.getNamingInternalToken());
        if (token.isEmpty()) token = trim(environment.getProperty("z.config.internal-token"));
        if (token.isEmpty()) token = trim(environment.getProperty("base.z.config.internal-token"));
        if (token.isEmpty()) token = trim(environment.getProperty("sso.internal-token"));
        if (token.isEmpty()) token = trim(environment.getProperty("base.sso.internal-token"));
        return token;
    }

    private static String normalizeUrlKey(String url) {
        String s = stripTrailingSlash(url);
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(0, scheme + 3).toLowerCase() + s.substring(scheme + 3);
        }
        return s.toLowerCase();
    }

    private ParsedRepo fetchRepo(Target t) {
        long start = System.nanoTime();
        ApiAssetModels.RepoAsset r = new ApiAssetModels.RepoAsset();
        r.setName(t.name);
        r.setBaseUrl(t.baseUrl == null ? "" : t.baseUrl);
        r.setSource(t.source);
        r.setFetchedAt(Instant.now().toString());
        r.setSpecUrl(t.specUrl);
        ParsedRepo pr = new ParsedRepo(r);
        if (t.preError != null) {
            r.setStatus("error");
            r.setError(t.preError);
            r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
            return pr;
        }
        try {
            Map<String, Object> spec;
            if (t.self) {
                OpenApiDocumentGenerator generator = generatorProvider == null ? null : generatorProvider.getIfAvailable();
                if (generator == null) {
                    throw new IllegalStateException("OpenApiDocumentGenerator 不可用");
                }
                spec = generator.generate();
            } else {
                spec = fetchSpecWithFallback(t);
                r.setSpecUrl(t.specUrl);
                if (props.isFetchRepoInfo() && t.baseUrl != null && !t.baseUrl.isEmpty()) {
                    enrichRepoInfo(t, r);
                }
            }
            if (spec == null) throw new IllegalStateException("返回空文档");
            parseSpec(t, spec, pr, r);
            r.setStatus("ok");
            r.setError("");
        } catch (Exception e) {
            r.setStatus("error");
            r.setError(shortError(e));
        }
        r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
        return pr;
    }

    private Map<String, Object> fetchSpecWithFallback(Target t) {
        List<String> urls = new ArrayList<>();
        if (t.directSpecUrl != null) {
            urls.add(t.directSpecUrl);
        } else {
            urls.add(stripTrailingSlash(t.baseUrl) + normalizePath(props.getOpenapiPath()));
            for (String p : props.getFallbackPaths()) {
                if (p != null && !p.trim().isEmpty()) {
                    urls.add(stripTrailingSlash(t.baseUrl) + normalizePath(p));
                }
            }
        }
        Exception last = null;
        for (int i = 0; i < urls.size(); i++) {
            String url = urls.get(i);
            try {
                Map<String, Object> body = restClient.get()
                        .uri(URI.create(url))
                        .accept(MediaType.APPLICATION_JSON)
                        .retrieve().body(Map.class);
                if (body == null) throw new IllegalStateException("返回空文档");
                t.specUrl = url;
                return body;
            } catch (HttpClientErrorException e) {
                last = e;
                if (i < urls.size() - 1 && e.getStatusCode() == HttpStatus.NOT_FOUND) {
                    continue;
                }
                throw new IllegalStateException("HTTP " + e.getStatusCode().value(), e);
            } catch (Exception e) {
                throw new IllegalStateException(shortError(e), e);
            }
        }
        throw new IllegalStateException("OpenAPI 文档不可获取", last);
    }

    private void enrichRepoInfo(Target t, ApiAssetModels.RepoAsset r) {
        try {
            String url = stripTrailingSlash(t.baseUrl) + normalizePath(props.getRepoInfoPath());
            Map<String, Object> body = restClient.get()
                    .uri(URI.create(url))
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve().body(Map.class);
            Map<String, Object> data = mapOf(mapOf(body).get("data"));
            if (data.isEmpty()) data = mapOf(body);
            String repo = str(data.get("repo"));
            if (!repo.isEmpty()) {
                r.setRepoInfoName(repo);
                if (t.autoName) r.setName(repo);
            }
            r.setArtifactId(str(data.get("artifactId")));
            r.setGitCommit(str(data.get("gitCommit")));
            r.setGitBranch(str(data.get("gitBranch")));
            if (r.getVersion() == null || r.getVersion().isEmpty()) {
                r.setVersion(str(data.get("version")));
            }
        } catch (Exception ignored) {
            // 自述端点不是每个仓都有，拿不到不影响 OpenAPI 资产归纳
        }
    }

    private void parseSpec(Target t, Map<String, Object> spec, ParsedRepo pr, ApiAssetModels.RepoAsset r) {
        Map<String, Object> info = mapOf(spec.get("info"));
        r.setTitle(str(info.get("title")));
        if (r.getVersion() == null || r.getVersion().isEmpty()) {
            r.setVersion(str(info.get("version")));
        }
        String openapi = str(spec.get("openapi"));
        if (openapi.isEmpty() && spec.get("swagger") != null) {
            openapi = "swagger " + spec.get("swagger");
        }
        r.setOpenapi(openapi);

        Map<String, String> methodMeta = methodMeta(spec);
        Map<String, Boolean> idempotentMeta = methodIdempotent(spec);
        Set<String> repoPaths = new HashSet<>();
        Set<String> repoTags = new HashSet<>();

        Map<String, Object> paths = mapOf(spec.get("paths"));
        for (Map.Entry<String, Object> pe : paths.entrySet()) {
            String path = pe.getKey();
            Map<String, Object> item = mapOf(pe.getValue());
            for (String m : HTTP_METHODS) {
                if (!item.containsKey(m)) continue;
                Map<String, Object> op = mapOf(item.get(m));
                ApiAssetModels.EndpointAsset e = new ApiAssetModels.EndpointAsset();
                e.setRepo(r.getName());
                e.setBaseUrl(r.getBaseUrl());
                e.setMethod(m.toUpperCase());
                e.setPath(path);
                e.setSummary(str(op.get("summary")));
                e.setDescription(str(op.get("description")));
                e.setOperationId(str(op.get("operationId")));
                List<String> tags = stringList(op.get("tags"));
                if (tags.isEmpty()) tags.add("default");
                e.setTags(tags);
                repoPaths.add(path);
                repoTags.addAll(tags);
                String key = e.getMethod() + " " + path;
                String opType = str(op.get("x-operation"));
                if (opType.isEmpty()) {
                    String metaType = methodMeta.get(key);
                    if (metaType != null) opType = metaType;
                }
                if (!opType.isEmpty()) e.setOperationType(opType);
                Boolean idem = op.containsKey("x-idempotent") ? bool(op.get("x-idempotent")) : null;
                if (idem == null) idem = idempotentMeta.get(key);
                e.setIdempotent(idem);
                e.setDeprecated(bool(op.get("deprecated")));
                e.setParameterCount(listOf(op.get("parameters")).size());
                e.setHasRequestBody(op.get("requestBody") != null);
                e.setResponseCodes(new ArrayList<>(mapOf(op.get("responses")).keySet()));
                pr.endpoints.add(e);
            }
        }

        Map<String, Object> schemas = mapOf(mapOf(spec.get("components")).get("schemas"));
        if (schemas.isEmpty()) schemas = mapOf(spec.get("definitions"));
        if (!schemas.isEmpty()) {
            for (Map.Entry<String, Object> se : schemas.entrySet()) {
                pr.models.add(parseSchemaModel(r.getName(), se.getKey(), mapOf(se.getValue())));
            }
        } else {
            for (Object om : listOf(spec.get("x-models"))) {
                pr.models.add(parseXModel(r.getName(), mapOf(om)));
            }
        }

        r.setEndpointCount(pr.endpoints.size());
        r.setPathCount(repoPaths.size());
        r.setModelCount(pr.models.size());
        r.setTagCount(repoTags.size());
        r.setCauseCount(listOf(spec.get("x-causes")).size());
        Object xMethods = spec.get("x-methods");
        if (xMethods instanceof Map) {
            r.setBizMethodCount(((Map<?, ?>) xMethods).size());
        } else if (xMethods instanceof List) {
            r.setBizMethodCount(((List<?>) xMethods).size());
        }
    }

    private ApiAssetModels.ModelAsset parseSchemaModel(String repo, String code, Map<String, Object> schema) {
        ApiAssetModels.ModelAsset m = new ApiAssetModels.ModelAsset();
        m.setRepo(repo);
        m.setCode(code);
        String title = str(schema.get("title"));
        m.setName(title.isEmpty() ? code : title);
        m.setDescription(str(schema.get("description")));
        m.setModule(str(schema.get("x-module")));
        List<ApiAssetModels.ModelFieldAsset> fields = new ArrayList<>();
        for (Map.Entry<String, Object> pe : mapOf(schema.get("properties")).entrySet()) {
            Map<String, Object> p = mapOf(pe.getValue());
            ApiAssetModels.ModelFieldAsset f = new ApiAssetModels.ModelFieldAsset();
            f.setFieldName(pe.getKey());
            f.setName(str(p.get("title")));
            String type = str(p.get("x-businessType"));
            if (type.isEmpty()) type = str(p.get("type"));
            f.setType(type.isEmpty() ? "string" : type);
            f.setDescription(str(p.get("description")));
            f.setRefModel(str(p.get("x-refModel")));
            f.setDictCode(str(p.get("x-dictCode")));
            fields.add(f);
        }
        m.setFields(fields);
        m.setFieldCount(fields.size());
        return m;
    }

    private ApiAssetModels.ModelAsset parseXModel(String repo, Map<String, Object> raw) {
        ApiAssetModels.ModelAsset m = new ApiAssetModels.ModelAsset();
        m.setRepo(repo);
        m.setCode(str(raw.get("code")));
        m.setName(str(raw.get("name")));
        m.setModule(str(raw.get("module")));
        m.setDescription(str(raw.get("description")));
        List<ApiAssetModels.ModelFieldAsset> fields = new ArrayList<>();
        for (Object fo : listOf(raw.get("fields"))) {
            Map<String, Object> fm = mapOf(fo);
            ApiAssetModels.ModelFieldAsset f = new ApiAssetModels.ModelFieldAsset();
            f.setFieldName(str(fm.get("fieldName")));
            f.setName(str(fm.get("name")));
            f.setType(str(fm.get("type")));
            f.setDescription(str(fm.get("description")));
            f.setRefModel(str(fm.get("refModel")));
            f.setDictCode(str(fm.get("dictCode")));
            fields.add(f);
        }
        m.setFields(fields);
        m.setFieldCount(fields.size());
        return m;
    }

    private Map<String, String> methodMeta(Map<String, Object> spec) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Object v : xMethodItems(spec)) {
            Map<String, Object> m = mapOf(v);
            Map<String, Object> api = mapOf(m.get("api"));
            if (api.isEmpty()) continue;
            String path = str(api.get("path"));
            String httpMethod = str(api.get("httpMethod"));
            String operation = str(m.get("operation"));
            if (!path.isEmpty() && !httpMethod.isEmpty() && !operation.isEmpty()) {
                out.put(httpMethod.toUpperCase() + " " + path, operation);
            }
        }
        return out;
    }

    private Map<String, Boolean> methodIdempotent(Map<String, Object> spec) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (Object v : xMethodItems(spec)) {
            Map<String, Object> m = mapOf(v);
            Map<String, Object> api = mapOf(m.get("api"));
            if (api.isEmpty()) continue;
            String path = str(api.get("path"));
            String httpMethod = str(api.get("httpMethod"));
            if (!path.isEmpty() && !httpMethod.isEmpty() && m.containsKey("idempotent")) {
                out.put(httpMethod.toUpperCase() + " " + path, bool(m.get("idempotent")));
            }
        }
        return out;
    }

    private List<Object> xMethodItems(Map<String, Object> spec) {
        Object raw = spec.get("x-methods");
        if (raw instanceof List) return listOf(raw);
        if (raw instanceof Map) return new ArrayList<>(mapOf(raw).values());
        return Collections.emptyList();
    }

    private List<String> namingServerAddrs() {
        String raw = props.getNamingServerAddr();
        if (trim(raw).isEmpty()) raw = environment.getProperty("z.config.server-addr");
        if (trim(raw).isEmpty()) raw = environment.getProperty("base.z.config.server-addr");
        if (trim(raw).isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String s = part.trim();
            if (s.isEmpty()) continue;
            if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
            out.add(stripTrailingSlash(s));
        }
        return out;
    }

    private String selfName() {
        String name = trim(props.getSelfName());
        if (name.isEmpty()) name = trim(environment.getProperty("z.repo.name"));
        if (name.isEmpty()) name = trim(environment.getProperty("spring.application.name"));
        return name.isEmpty() ? "self" : name;
    }

    private String localBaseUrl() {
        String port = trim(environment.getProperty("local.server.port"));
        if (port.isEmpty()) port = trim(environment.getProperty("server.port"));
        return port.isEmpty() ? "local" : "http://127.0.0.1:" + port;
    }

    // ---------- helpers ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : Collections.emptyMap();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> listOf(Object o) {
        return o instanceof List ? (List<Object>) o : Collections.emptyList();
    }

    private static List<String> stringList(Object o) {
        List<String> out = new ArrayList<>();
        for (Object v : listOf(o)) {
            if (v != null && !v.toString().isEmpty()) out.add(v.toString());
        }
        return out;
    }

    private static List<Object> dataList(Map<String, Object> resp) {
        if (resp == null) return Collections.emptyList();
        if (resp.containsKey("success") && !bool(resp.get("success"))) {
            String msg = str(resp.get("message"));
            if (msg.isEmpty()) msg = str(resp.get("msg"));
            throw new IllegalStateException("服务返回失败" + (msg.isEmpty() ? "" : "：" + msg));
        }
        Object data = resp.get("data");
        if (data == null) return Collections.emptyList();
        if (data instanceof List) return listOf(data);
        throw new IllegalStateException("响应 data 不是列表");
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static boolean bool(Object o) {
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).intValue() != 0;
        return o != null && ("true".equalsIgnoreCase(o.toString()) || "1".equals(o.toString()));
    }

    private static String numberString(Object o) {
        if (o == null) return "";
        if (o instanceof Number) {
            Number n = (Number) o;
            if (n instanceof Double || n instanceof Float) return String.valueOf(n.intValue());
            return String.valueOf(n.longValue());
        }
        return o.toString().trim();
    }

    private static String stripTrailingSlash(String s) {
        String out = trim(s);
        while (out.endsWith("/") && out.length() > 1) out = out.substring(0, out.length() - 1);
        return out;
    }

    private static String normalizePath(String p) {
        if (p == null || p.trim().isEmpty()) return "/";
        String s = p.trim();
        return s.startsWith("/") ? s : "/" + s;
    }

    private static String hostLabel(String url) {
        String s = url;
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        return s.isEmpty() ? "repo" : s;
    }

    private static String shortError(Throwable e) {
        if (e == null) return "未知错误";
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String msg = root.getMessage();
        if (msg == null || msg.trim().isEmpty()) msg = e.getMessage();
        if (msg == null || msg.trim().isEmpty()) msg = root.getClass().getSimpleName();
        msg = msg.trim();
        return msg.length() > 240 ? msg.substring(0, 240) + "..." : msg;
    }

    private static final class Target {
        String name;
        String baseUrl;
        String source;
        String specUrl;
        String directSpecUrl;
        String preError;
        boolean self;
        boolean autoName;
    }

    private static final class ParsedRepo {
        final ApiAssetModels.RepoAsset repo;
        final List<ApiAssetModels.EndpointAsset> endpoints = new ArrayList<>();
        final List<ApiAssetModels.ModelAsset> models = new ArrayList<>();

        ParsedRepo(ApiAssetModels.RepoAsset repo) {
            this.repo = repo;
        }
    }

    private static final class Snapshot {
        final ApiAssetModels.Overview overview;
        final List<ApiAssetModels.EndpointAsset> endpoints;
        final List<ApiAssetModels.ModelAsset> models;

        Snapshot(ApiAssetModels.Overview overview,
                 List<ApiAssetModels.EndpointAsset> endpoints,
                 List<ApiAssetModels.ModelAsset> models) {
            this.overview = overview;
            this.endpoints = endpoints;
            this.models = models;
        }
    }

    private static final class TagStatBuilder {
        final String name;
        int count;
        final Set<String> repos = new LinkedHashSet<>();

        TagStatBuilder(String name) {
            this.name = name;
        }
    }
}
