package com.zifang.z.meta.web.asset;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import com.zifang.util.core.lang.StringUtil;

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
    private final ObjectMapper objectMapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final Object refreshLock = new Object();
    private final Object historyLock = new Object();
    private volatile String lastHistorySignature;
    private volatile Snapshot cached;
    private volatile long cachedAt;
    private ScheduledExecutorService scheduler;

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

    @PostConstruct
    public void startScheduler() {
        if (!props.isScheduleEnabled()) return;
        long interval = Math.max(10, props.getRefreshIntervalSeconds());
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "z-meta-asset-snapshot");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                snapshot(true);
            } catch (Throwable ignored) {
            }
        }, interval, interval, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stopScheduler() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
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

    public ApiAssetModels.Page<ApiAssetModels.EndpointAsset> endpointsPage(String repo, String method, String tag, String keyword,
                                                                              int offset, int limit) {
        List<ApiAssetModels.EndpointAsset> all = endpoints(repo, method, tag, keyword);
        int off = Math.max(0, offset);
        int lim = limit <= 0 ? 100 : Math.min(limit, 1000);
        ApiAssetModels.Page<ApiAssetModels.EndpointAsset> page = new ApiAssetModels.Page<>();
        page.setTotal(all.size());
        page.setOffset(off);
        page.setLimit(lim);
        page.setItems(off >= all.size() ? Collections.emptyList() : new ArrayList<>(all.subList(off, Math.min(all.size(), off + lim))));
        return page;
    }

    public ApiAssetModels.Page<ApiAssetModels.ModelAsset> modelsPage(String repo, String keyword, int offset, int limit) {
        List<ApiAssetModels.ModelAsset> all = models(repo, keyword);
        int off = Math.max(0, offset);
        int lim = limit <= 0 ? 100 : Math.min(limit, 1000);
        ApiAssetModels.Page<ApiAssetModels.ModelAsset> page = new ApiAssetModels.Page<>();
        page.setTotal(all.size());
        page.setOffset(off);
        page.setLimit(lim);
        page.setItems(off >= all.size() ? Collections.emptyList() : new ArrayList<>(all.subList(off, Math.min(all.size(), off + lim))));
        return page;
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
            sanitize(fresh);
            cached = fresh;
            cachedAt = System.currentTimeMillis();
            persistSnapshot(fresh);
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
                .flatMap(List::stream)
                .collect(Collectors.toList());

        List<ApiAssetModels.RepoAsset> repos = new ArrayList<>();
        List<ApiAssetModels.EndpointAsset> endpoints = new ArrayList<>();
        List<ApiAssetModels.ModelAsset> models = new ArrayList<>();
        Map<String, RawEndpoint> rawEndpoints = new LinkedHashMap<>();
        Map<String, ApiAssetModels.EndpointContract> contracts = new LinkedHashMap<>();
        Map<String, Map<String, Object>> securitySchemesByRepo = new LinkedHashMap<>();
        for (ParsedRepo pr : parsed) {
            repos.add(pr.repo);
            endpoints.addAll(pr.endpoints);
            models.addAll(pr.models);
            rawEndpoints.putAll(pr.rawEndpoints);
            contracts.putAll(pr.contracts);
            if (pr.repo.getName() != null) {
                securitySchemesByRepo.put(pr.repo.getName(), pr.securitySchemes);
            }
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
        return new Snapshot(overview, endpoints, models, rawEndpoints, contracts, securitySchemesByRepo);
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

            List<Map<String, Object>> chosenList = new ArrayList<>();
            Map<String, Object> fallbackInst = null;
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
                    if (healthy) chosenList.add(inst);
                    else if (fallbackInst == null) fallbackInst = inst;
                }
            } catch (Exception e) {
                queryError = shortError(e);
            }
            if (chosenList.isEmpty() && fallbackInst != null) chosenList.add(fallbackInst);

            Target t = new Target();
            t.name = serviceName;
            t.source = "naming";
            t.autoName = false;
            if (chosenList.isEmpty()) {
                t.baseUrl = "";
                t.preError = queryError != null ? "查询命名实例失败：" + queryError : "命名中心无可用实例";
                String key = "naming-missing:" + serviceName;
                if (keys.add(key)) targets.add(t);
                continue;
            }
            List<String> candidates = new ArrayList<>();
            for (Map<String, Object> inst : chosenList) {
                String u = namingBaseUrl(inst);
                if (!u.isEmpty() && !candidates.contains(u)) candidates.add(u);
            }
            t.baseUrl = candidates.get(0);
            t.candidateBaseUrls = candidates;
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

    private String namingBaseUrl(Map<String, Object> inst) {
        Map<String, Object> meta = mapOf(inst.get("metadata"));
        for (String key : new String[]{"baseUrl", "base-url", "url", "address"}) {
            String direct = stripTrailingSlash(str(meta.get(key)));
            if (direct.startsWith("http://") || direct.startsWith("https://")) {
                return direct;
            }
        }
        String scheme = trim(str(meta.get("scheme")));
        if (scheme.isEmpty()) scheme = trim(str(meta.get("protocol")));
        if (scheme.isEmpty() && (bool(meta.get("secure")) || bool(meta.get("ssl")))) {
            scheme = "https";
        }
        if (scheme.isEmpty()) scheme = trim(props.getNamingScheme());
        if (scheme.isEmpty()) scheme = "http";
        String contextPath = trim(str(meta.get("contextPath")));
        if (contextPath.isEmpty()) contextPath = trim(str(meta.get("context-path")));
        if (contextPath.isEmpty()) contextPath = trim(props.getNamingContextPath());
        if (!contextPath.isEmpty() && !contextPath.startsWith("/")) contextPath = "/" + contextPath;
        contextPath = stripTrailingSlash(contextPath);
        if ("/".equals(contextPath)) contextPath = "";
        return scheme + "://" + str(inst.get("ip")).trim() + ":" + numberString(inst.get("port")) + contextPath;
    }

    private List<ParsedRepo> fetchRepo(Target t) {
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
            return Collections.singletonList(pr);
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
                r.setBaseUrl(t.baseUrl == null ? "" : t.baseUrl);
                r.setSpecUrl(t.specUrl);
                if (props.isFetchRepoInfo() && t.baseUrl != null && !t.baseUrl.isEmpty()) {
                    enrichRepoInfo(t, r);
                }
            }
            if (spec == null) throw new IllegalStateException("返回空文档");
            List<ParsedRepo> parsed = parseSpec(t, spec, pr, r);
            long latencyMs = (System.nanoTime() - start) / 1_000_000;
            for (ParsedRepo p : parsed) {
                p.repo.setStatus("ok");
                p.repo.setError("");
                p.repo.setLatencyMs(latencyMs);
            }
            return parsed;
        } catch (Exception e) {
            r.setStatus("error");
            r.setError(shortError(e));
            r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
            return Collections.singletonList(pr);
        }
    }

    private Map<String, Object> fetchSpecWithFallback(Target t) {
        List<String> bases = new ArrayList<>();
        if (t.directSpecUrl != null) {
            bases.add(null);
        } else {
            if (t.baseUrl != null && !t.baseUrl.isEmpty()) bases.add(t.baseUrl);
            for (String c : t.candidateBaseUrls) {
                if (c != null && !c.isEmpty() && !bases.contains(c)) bases.add(c);
            }
        }
        Exception last = null;
        for (String base : bases) {
            List<String> urls = new ArrayList<>();
            if (base == null) {
                urls.add(t.directSpecUrl);
            } else {
                urls.add(stripTrailingSlash(base) + normalizePath(props.getOpenapiPath()));
                for (String p : props.getFallbackPaths()) {
                    if (p != null && !p.trim().isEmpty()) {
                        urls.add(stripTrailingSlash(base) + normalizePath(p));
                    }
                }
            }
            for (int i = 0; i < urls.size(); i++) {
                String url = urls.get(i);
                try {
                    RestClient.RequestHeadersSpec<?> req = restClient.get()
                            .uri(URI.create(url))
                            .accept(MediaType.APPLICATION_JSON);
                    String token = namingInternalToken();
                    if (!token.isEmpty()) req = req.header("X-Z-Internal-Token", token);
                    Map<String, Object> body = req.retrieve().body(Map.class);
                    if (body == null) throw new IllegalStateException("返回空文档");
                    if (base != null) t.baseUrl = base;
                    t.specUrl = url;
                    return body;
                } catch (HttpClientErrorException e) {
                    last = e;
                    if (i < urls.size() - 1 && e.getStatusCode() == HttpStatus.NOT_FOUND) {
                        continue;
                    }
                    if (!bases.isEmpty() && base != bases.get(bases.size() - 1)) {
                        break;
                    }
                    throw new IllegalStateException("HTTP " + e.getStatusCode().value(), e);
                } catch (Exception e) {
                    last = e;
                    if (!bases.isEmpty() && base != bases.get(bases.size() - 1)) {
                        break;
                    }
                    throw new IllegalStateException(shortError(e), e);
                }
            }
        }
        throw new IllegalStateException("OpenAPI 文档不可获取", last);
    }

    private void enrichRepoInfo(Target t, ApiAssetModels.RepoAsset r) {
        try {
            String url = stripTrailingSlash(t.baseUrl) + normalizePath(props.getRepoInfoPath());
            RestClient.RequestHeadersSpec<?> req = restClient.get()
                    .uri(URI.create(url))
                    .accept(MediaType.APPLICATION_JSON);
            String token = namingInternalToken();
            if (!token.isEmpty()) req = req.header("X-Z-Internal-Token", token);
            Map<String, Object> body = req.retrieve().body(Map.class);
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

    private List<ParsedRepo> parseSpec(Target t, Map<String, Object> spec, ParsedRepo basePr, ApiAssetModels.RepoAsset r) {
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

        boolean split = t.self && props.isSplitSelfByModule();
        Map<String, ParsedRepo> groups = new LinkedHashMap<>();
        Map<String, String> methodMeta = methodMeta(spec);
        Map<String, Boolean> idempotentMeta = methodIdempotent(spec);

        Map<String, Object> componentSchemas = mapOf(mapOf(spec.get("components")).get("schemas"));
        if (componentSchemas.isEmpty()) componentSchemas = mapOf(spec.get("definitions"));
        Map<String, Object> securitySchemes = mapOf(mapOf(spec.get("components")).get("securitySchemes"));
        if (securitySchemes.isEmpty()) securitySchemes = mapOf(spec.get("securityDefinitions"));
        List<Object> globalSecurity = opSecurityList(spec.get("security"));
        basePr.securitySchemes = securitySchemes;

        Map<String, Object> paths = mapOf(spec.get("paths"));
        for (Map.Entry<String, Object> pe : paths.entrySet()) {
            String path = pe.getKey();
            Map<String, Object> item = mapOf(pe.getValue());
            for (String m : HTTP_METHODS) {
                if (!item.containsKey(m)) continue;
                Map<String, Object> op = mapOf(item.get(m));
                List<String> tags = stringList(op.get("tags"));
                String repoName = split
                        ? classifyEndpoint(tags, str(op.get("operationId")), t.name)
                        : r.getName();
                ParsedRepo pr = split ? group(groups, t, r, repoName) : basePr;
                if (tags.isEmpty()) tags.add("default");
                ApiAssetModels.EndpointAsset e = new ApiAssetModels.EndpointAsset();
                e.setRepo(pr.repo.getName());
                e.setBaseUrl(pr.repo.getBaseUrl());
                e.setMethod(m.toUpperCase());
                e.setPath(path);
                e.setSummary(str(op.get("summary")));
                e.setDescription(str(op.get("description")));
                e.setOperationId(str(op.get("operationId")));
                e.setTags(tags);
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

                RawEndpoint raw = new RawEndpoint();
                raw.repo = e.getRepo();
                raw.method = e.getMethod();
                raw.path = e.getPath();
                raw.components = componentSchemas;
                List<Object> opSecurity = opSecurityList(op.get("security"));
                if (op.containsKey("security")) {
                    raw.secured = !opSecurity.isEmpty();
                } else {
                    raw.secured = !globalSecurity.isEmpty();
                }
                Map<String, Object> rb = mapOf(op.get("requestBody"));
                Map<String, Object> reqSchema = firstContentSchema(rb);
                if (reqSchema.isEmpty()) reqSchema = swaggerBodySchema(op);
                raw.requestSchema = reqSchema;
                raw.requestBodySchema = reqSchema;
                raw.requestBodyRequired = !rb.isEmpty() && bool(rb.get("required"));
                raw.hasInputConstraints = opHasConstraints(op, componentSchemas) || schemaHasConstraints(reqSchema, componentSchemas, 0);
                Map<String, Object> responses = mapOf(op.get("responses"));
                for (Map.Entry<String, Object> re : responses.entrySet()) {
                    Map<String, Object> resp = mapOf(re.getValue());
                    Map<String, Object> schema = firstContentSchema(resp);
                    if (schema.isEmpty()) schema = mapOf(resp.get("schema"));
                    if (!schema.isEmpty()) raw.responseSchemas.put(re.getKey(), schema);
                }
                String epKey = endpointKeyFor(e);
                pr.rawEndpoints.put(epKey, raw);
                pr.contracts.put(epKey, buildContract(e, raw, op));
            }
        }

        Map<String, Object> schemas = componentSchemas;
        if (!schemas.isEmpty()) {
            for (Map.Entry<String, Object> se : schemas.entrySet()) {
                Map<String, Object> schema = mapOf(se.getValue());
                String repoName = split
                        ? classifyModel(schema.get("x-module"), schema.get("x-className"), t.name)
                        : r.getName();
                ParsedRepo pr = split ? group(groups, t, r, repoName) : basePr;
                pr.models.add(parseSchemaModel(pr.repo.getName(), se.getKey(), schema));
            }
        } else {
            for (Object om : listOf(spec.get("x-models"))) {
                Map<String, Object> raw = mapOf(om);
                String repoName = split
                        ? classifyModel(raw.get("module"), raw.get("className"), t.name)
                        : r.getName();
                ParsedRepo pr = split ? group(groups, t, r, repoName) : basePr;
                pr.models.add(parseXModel(pr.repo.getName(), raw));
            }
        }

        List<Object> causes = listOf(spec.get("x-causes"));
        if (split) {
            for (Object cv : causes) {
                Map<String, Object> cm = mapOf(cv);
                String repoName = classifySource(str(cm.get("source")), t.name);
                ParsedRepo gp = group(groups, t, r, repoName);
                gp.repo.setCauseCount(gp.repo.getCauseCount() + 1);
            }
        } else {
            r.setCauseCount(causes.size());
        }
        List<Object> xMethodItems = xMethodItems(spec);
        if (split) {
            for (Object mv : xMethodItems) {
                Map<String, Object> mm = mapOf(mv);
                String repoName = classifyMethod(mm, t.name);
                ParsedRepo gp = group(groups, t, r, repoName);
                gp.repo.setBizMethodCount(gp.repo.getBizMethodCount() + 1);
            }
        } else {
            r.setBizMethodCount(xMethodItems.size());
        }

        if (!split || groups.isEmpty()) {
            finalizeParsedRepo(basePr);
            return Collections.singletonList(basePr);
        }
        List<ParsedRepo> out = new ArrayList<>(groups.values());
        for (ParsedRepo gp : out) {
            gp.securitySchemes = securitySchemes;
            finalizeParsedRepo(gp);
        }
        return out;
    }

    private ParsedRepo group(Map<String, ParsedRepo> groups, Target t, ApiAssetModels.RepoAsset base, String name) {
        return groups.computeIfAbsent(name, n -> {
            ApiAssetModels.RepoAsset r = new ApiAssetModels.RepoAsset();
            r.setName(n);
            r.setBaseUrl(base.getBaseUrl());
            r.setSource(t.source);
            r.setStatus("ok");
            r.setError("");
            r.setTitle(base.getTitle());
            r.setVersion(base.getVersion());
            r.setOpenapi(base.getOpenapi());
            r.setSpecUrl(base.getSpecUrl());
            r.setFetchedAt(base.getFetchedAt());
            return new ParsedRepo(r);
        });
    }

    private void finalizeParsedRepo(ParsedRepo pr) {
        Set<String> paths = new HashSet<>();
        Set<String> tags = new HashSet<>();
        for (ApiAssetModels.EndpointAsset e : pr.endpoints) {
            paths.add(e.getPath());
            if (e.getTags() != null) tags.addAll(e.getTags());
        }
        pr.repo.setEndpointCount(pr.endpoints.size());
        pr.repo.setPathCount(paths.size());
        pr.repo.setModelCount(pr.models.size());
        pr.repo.setTagCount(tags.size());
    }

    private String classifyEndpoint(List<String> tags, String operationId, String fallback) {
        for (String tag : tags) {
            String t = trim(tag);
            if (t.matches("z-[a-z0-9-]+")) return t;
        }
        String fromClass = repoFromClass(operationId);
        if (!fromClass.isEmpty()) return fromClass;
        for (String tag : tags) {
            String t = trim(tag);
            if (t.matches("[A-Za-z][A-Za-z0-9_-]*")) return t;
        }
        return fallback;
    }

    private String classifyModel(Object module, Object className, String fallback) {
        String mod = trim(str(module));
        if (!mod.isEmpty() && mod.matches("[a-z0-9-]+")) {
            return mod.startsWith("z-") ? mod : "z-" + mod;
        }
        if (mod.matches("z-[a-z0-9-]+")) return mod;
        String fromClass = repoFromClass(str(className));
        if (!fromClass.isEmpty()) return fromClass;
        return fallback;
    }

    private String classifySource(String source, String fallback) {
        String fromClass = repoFromClass(source);
        return fromClass.isEmpty() ? fallback : fromClass;
    }

    private String classifyMethod(Map<String, Object> method, String fallback) {
        Map<String, Object> api = mapOf(method.get("api"));
        String fromTags = "";
        for (Object tv : listOf(api.get("tags"))) {
            String tag = trim(str(tv));
            if (tag.matches("z-[a-z0-9-]+")) {
                fromTags = tag;
                break;
            }
        }
        String cls = str(method.get("declaring_class"));
        if (cls.isEmpty()) cls = str(api.get("declaring_class"));
        String fromClass = repoFromClass(cls);
        if (!fromClass.isEmpty()) return fromClass;
        String mod = trim(str(method.get("module")));
        if (!mod.isEmpty() && mod.matches("[a-z0-9-]+")) {
            return mod.startsWith("z-") ? mod : "z-" + mod;
        }
        if (!fromTags.isEmpty()) return fromTags;
        return fallback;
    }

    private String repoFromClass(String declaration) {
        String s = trim(declaration);
        if (s.isEmpty()) return "";
        int hash = s.indexOf('#');
        if (hash > 0) s = s.substring(0, hash);
        String[] parts = s.split("\\.");
        if (parts.length < 3 || !"com".equals(parts[0]) || !"zifang".equals(parts[1])) {
            return "";
        }
        String segment;
        if ("z".equals(parts[2]) && parts.length >= 4) {
            segment = parts[3];
        } else {
            segment = parts[2];
        }
        segment = segment.toLowerCase().replace('_', '-');
        if (segment.isEmpty() || !segment.matches("[a-z0-9-]+")) return "";
        return segment.startsWith("z-") ? segment : "z-" + segment;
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

    public List<ApiAssetModels.HistoryEntry> history() {
        List<ApiAssetModels.HistoryEntry> out = new ArrayList<>();
        if (!props.isHistoryEnabled()) return out;
        Path dir = historyDir();
        if (!Files.isDirectory(dir)) return out;
        synchronized (historyLock) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "snapshot-*.meta.json")) {
                for (Path file : stream) {
                    try {
                        ApiAssetModels.HistoryEntry entry = objectMapper.readValue(file.toFile(),
                                ApiAssetModels.HistoryEntry.class);
                        if (entry != null && entry.getId() != null) out.add(entry);
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {
            }
        }
        out.sort(Comparator.comparingLong(ApiAssetModels.HistoryEntry::getCreatedAt).reversed());
        return out;
    }

    public ApiAssetModels.DiffResult diff(String fromId, String toId) {
        ApiAssetModels.DiffResult diff = new ApiAssetModels.DiffResult();
        List<ApiAssetModels.HistoryEntry> entries = history();
        if (entries.isEmpty()) {
            diff.setMessage("暂无历史快照（z.meta.assets.history-enabled 未开启或无快照）");
            return diff;
        }
        String to = safeId(toId);
        String from = safeId(fromId);
        if (to.isEmpty()) to = entries.get(0).getId();
        ApiAssetModels.HistoryEntry toEntry = findHistory(entries, to);
        if (toEntry == null) {
            diff.setMessage("未找到目标快照：" + to);
            return diff;
        }
        if (from.isEmpty()) {
            int idx = entries.indexOf(toEntry);
            if (idx + 1 < entries.size()) from = entries.get(idx + 1).getId();
        }
        if (from.isEmpty()) {
            diff.setMessage("需要至少两份不同的历史快照才能对比");
            diff.setToId(to);
            diff.setToGeneratedAt(toEntry.getGeneratedAt());
            return diff;
        }
        if (from.equals(to)) {
            diff.setMessage("源快照与目标快照相同");
            diff.setFromId(from);
            diff.setToId(to);
            return diff;
        }
        ApiAssetModels.HistoryEntry fromEntry = findHistory(entries, from);
        if (fromEntry == null) {
            diff.setMessage("未找到源快照：" + from);
            return diff;
        }
        StoredSnapshot a = loadStored(from);
        StoredSnapshot b = loadStored(to);
        if (a == null || b == null) {
            diff.setMessage("历史快照文件缺失或损坏");
            return diff;
        }
        diff.setFromId(from);
        diff.setToId(to);
        diff.setFromGeneratedAt(fromEntry.getGeneratedAt());
        diff.setToGeneratedAt(toEntry.getGeneratedAt());

        Map<String, ApiAssetModels.EndpointAsset> aEp = new LinkedHashMap<>();
        Map<String, String> aEpSig = new LinkedHashMap<>();
        if (a.getEndpoints() != null) {
            for (ApiAssetModels.EndpointAsset e : a.getEndpoints()) {
                String key = endpointKey(e);
                aEp.put(key, e);
                aEpSig.put(key, endpointFingerprint(e));
            }
        }
        Map<String, ApiAssetModels.EndpointAsset> bEp = new LinkedHashMap<>();
        Map<String, String> bEpSig = new LinkedHashMap<>();
        if (b.getEndpoints() != null) {
            for (ApiAssetModels.EndpointAsset e : b.getEndpoints()) {
                String key = endpointKey(e);
                bEp.put(key, e);
                bEpSig.put(key, endpointFingerprint(e));
            }
        }
        for (String key : bEp.keySet()) {
            if (!aEp.containsKey(key)) diff.getAddedEndpoints().add(key);
            else if (!bEpSig.get(key).equals(aEpSig.get(key))) diff.getChangedEndpoints().add(key);
        }
        for (String key : aEp.keySet()) {
            if (!bEp.containsKey(key)) diff.getRemovedEndpoints().add(key);
        }

        Map<String, String> aModelSig = new LinkedHashMap<>();
        if (a.getModels() != null) {
            for (ApiAssetModels.ModelAsset m : a.getModels()) aModelSig.put(modelKey(m), modelFingerprint(m));
        }
        Map<String, String> bModelSig = new LinkedHashMap<>();
        if (b.getModels() != null) {
            for (ApiAssetModels.ModelAsset m : b.getModels()) bModelSig.put(modelKey(m), modelFingerprint(m));
        }
        for (String key : bModelSig.keySet()) {
            if (!aModelSig.containsKey(key)) diff.getAddedModels().add(key);
            else if (!bModelSig.get(key).equals(aModelSig.get(key))) diff.getChangedModels().add(key);
        }
        for (String key : aModelSig.keySet()) {
            if (!bModelSig.containsKey(key)) diff.getRemovedModels().add(key);
        }
        Collections.sort(diff.getAddedEndpoints());
        Collections.sort(diff.getRemovedEndpoints());
        Collections.sort(diff.getChangedEndpoints());
        Collections.sort(diff.getAddedModels());
        Collections.sort(diff.getRemovedModels());
        Collections.sort(diff.getChangedModels());
        applySemanticDiff(diff, a, b);
        return diff;
    }

    public Map<String, Object> export() {
        Snapshot s = snapshot(false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("exportedAt", Instant.now().toString());
        out.put("overview", s.overview);
        out.put("endpoints", s.endpoints);
        out.put("models", s.models);
        return out;
    }

    // ---------- semantic contract, mock, validation & security ----------

    private static String endpointKeyFor(ApiAssetModels.EndpointAsset e) {
        return nullToEmpty(e.getRepo()) + " " + nullToEmpty(e.getMethod()) + " " + nullToEmpty(e.getPath());
    }

    private static List<Object> opSecurityList(Object raw) {
        return raw instanceof List ? listOf(raw) : Collections.emptyList();
    }

    private static Map<String, Object> firstContentSchema(Map<String, Object> holder) {
        Map<String, Object> content = mapOf(holder.get("content"));
        for (Object mediaObj : content.values()) {
            Map<String, Object> schema = mapOf(mapOf(mediaObj).get("schema"));
            if (!schema.isEmpty()) return schema;
        }
        return Collections.emptyMap();
    }

    private static Map<String, Object> swaggerBodySchema(Map<String, Object> op) {
        List<Object> params = listOf(op.get("parameters"));
        for (Object po : params) {
            Map<String, Object> p = mapOf(po);
            if ("body".equalsIgnoreCase(str(p.get("in")))) {
                Map<String, Object> schema = mapOf(p.get("schema"));
                if (!schema.isEmpty()) return schema;
            }
        }
        Map<String, Object> props = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (Object po : params) {
            Map<String, Object> p = mapOf(po);
            if (!"formData".equalsIgnoreCase(str(p.get("in")))) continue;
            String name = str(p.get("name"));
            if (name.isEmpty()) continue;
            Map<String, Object> prop = new LinkedHashMap<>();
            String type = str(p.get("type"));
            prop.put("type", type.isEmpty() ? "string" : type);
            Object format = p.get("format");
            if (format != null) prop.put("format", format);
            Object desc = p.get("description");
            if (desc != null) prop.put("description", desc);
            props.put(name, prop);
            if (bool(p.get("required"))) required.add(name);
        }
        if (props.isEmpty()) return Collections.emptyMap();
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        if (!required.isEmpty()) schema.put("required", required);
        return schema;
    }

    private ApiAssetModels.EndpointContract buildContract(ApiAssetModels.EndpointAsset e, RawEndpoint raw,
                                                           Map<String, Object> op) {
        ApiAssetModels.EndpointContract c = new ApiAssetModels.EndpointContract();
        c.setRepo(e.getRepo());
        c.setMethod(e.getMethod());
        c.setPath(e.getPath());
        c.setHasRequestBody(!raw.requestSchema.isEmpty() || e.isHasRequestBody());
        c.setRequestBodyRequired(raw.requestBodyRequired);
        c.setRequestRootType(rootType(raw.requestSchema, raw.components));
        c.setRequestFields(flattenSchema(raw.requestSchema, raw.components));
        List<ApiAssetModels.ParamContract> params = new ArrayList<>();
        for (Object po : listOf(op.get("parameters"))) {
            Map<String, Object> p = mapOf(po);
            String in = str(p.get("in"));
            if ("body".equalsIgnoreCase(in)) continue;
            ApiAssetModels.ParamContract pc = new ApiAssetModels.ParamContract();
            pc.setName(str(p.get("name")));
            pc.setIn(in.isEmpty() ? "query" : in);
            pc.setRequired(bool(p.get("required")) || "path".equalsIgnoreCase(in));
            Map<String, Object> pschema = mapOf(p.get("schema"));
            if (pschema.isEmpty()) pschema = p;
            pc.setType(typeSignature(pschema, raw.components, 0, new HashSet<>()));
            params.add(pc);
        }
        c.setParameters(params);
        c.setResponseCodes(new ArrayList<>(raw.responseSchemas.keySet()));
        String status = pickSuccessStatus(raw.responseSchemas);
        c.setResponseStatus(status);
        Map<String, Object> respSchema = status.isEmpty() ? Collections.emptyMap() : raw.responseSchemas.get(status);
        c.setResponseRootType(rootType(respSchema, raw.components));
        c.setResponseFields(flattenSchema(respSchema, raw.components));
        return c;
    }

    private static String pickSuccessStatus(Map<String, Map<String, Object>> responses) {
        if (responses == null || responses.isEmpty()) return "";
        if (responses.containsKey("200")) return "200";
        for (String code : responses.keySet()) {
            if (code.startsWith("2")) return code;
        }
        return responses.keySet().iterator().next();
    }

    private static Map<String, Object> resolveRef(Map<String, Object> schema, Map<String, Object> components) {
        if (schema == null || schema.isEmpty()) return Collections.emptyMap();
        Object refObj = schema.get("$ref");
        if (refObj == null) return schema;
        String ref = str(refObj);
        String name = ref.substring(ref.lastIndexOf('/') + 1);
        Map<String, Object> target = mapOf(components.get(name));
        if (target.isEmpty()) return schema;
        Map<String, Object> merged = new LinkedHashMap<>(target);
        for (Map.Entry<String, Object> en : schema.entrySet()) {
            if (!"$ref".equals(en.getKey())) merged.putIfAbsent(en.getKey(), en.getValue());
        }
        return merged;
    }

    private static String rootType(Map<String, Object> schema, Map<String, Object> components) {
        if (schema == null || schema.isEmpty()) return "";
        Object ref = schema.get("$ref");
        if (ref != null) {
            String r = str(ref);
            return "$ref:" + r.substring(r.lastIndexOf('/') + 1);
        }
        return typeSignature(schema, components, 0, new HashSet<>());
    }

    private static String typeSignature(Map<String, Object> schema, Map<String, Object> components,
                                        int depth, Set<String> stack) {
        if (schema == null || schema.isEmpty() || depth > 8) return "";
        Object ref = schema.get("$ref");
        if (ref != null) {
            String name = str(ref);
            name = name.substring(name.lastIndexOf('/') + 1);
            if (!stack.add(name)) return "object";
            try {
                return typeSignature(resolveRef(schema, components), components, depth + 1, stack);
            } finally {
                stack.remove(name);
            }
        }
        Object enumVal = schema.get("enum");
        if (enumVal instanceof List && !((List<?>) enumVal).isEmpty()) {
            List<String> vals = new ArrayList<>();
            for (Object v : (List<?>) enumVal) vals.add(str(v));
            String t = str(schema.get("type"));
            return (t.isEmpty() || "string".equals(t) ? "enum" : t + ":enum") + "{" + String.join("|", vals) + "}";
        }
        Object typeObj = schema.get("type");
        String type = "";
        if (typeObj instanceof List) {
            for (Object to : (List<?>) typeObj) {
                String ts = str(to);
                if (!ts.isEmpty() && !"null".equals(ts)) {
                    type = ts;
                    break;
                }
            }
        } else {
            type = str(typeObj);
        }
        if (type.isEmpty()) {
            if (schema.get("properties") instanceof Map) type = "object";
            else if (schema.get("items") instanceof Map) type = "array";
            else return "object";
        }
        if ("array".equals(type)) {
            Map<String, Object> items = mapOf(schema.get("items"));
            String itemType = items.isEmpty() ? "object" : typeSignature(items, components, depth + 1, stack);
            return "array<" + (itemType.isEmpty() ? "object" : itemType) + ">";
        }
        return type;
    }

    private static List<ApiAssetModels.FieldContract> flattenSchema(Map<String, Object> schema,
                                                                     Map<String, Object> components) {
        LinkedHashMap<String, ApiAssetModels.FieldContract> out = new LinkedHashMap<>();
        flattenInto(schema, components, "", false, 0, new HashSet<>(), out);
        return new ArrayList<>(out.values());
    }

    private static void flattenInto(Map<String, Object> schema, Map<String, Object> components, String prefix,
                                    boolean required, int depth, Set<String> stack,
                                    LinkedHashMap<String, ApiAssetModels.FieldContract> out) {
        if (schema == null || schema.isEmpty() || depth > 4 || out.size() >= 150) return;
        Object refObj = schema.get("$ref");
        if (refObj != null) {
            String name = str(refObj);
            name = name.substring(name.lastIndexOf('/') + 1);
            if (!stack.add(name)) return;
            try {
                Map<String, Object> resolved = resolveRef(schema, components);
                flattenInto(resolved, components, prefix, required, depth, stack, out);
            } finally {
                stack.remove(name);
            }
            return;
        }
        Object allOf = schema.get("allOf");
        if (allOf instanceof List) {
            for (Object sub : (List<?>) allOf) {
                flattenInto(mapOf(sub), components, prefix, required, depth, stack, out);
            }
        }
        Map<String, Object> props = mapOf(schema.get("properties"));
        List<String> reqList = stringList(schema.get("required"));
        if (!props.isEmpty()) {
            for (Map.Entry<String, Object> pe : props.entrySet()) {
                if (out.size() >= 150) return;
                String name = pe.getKey();
                String path = prefix.isEmpty() ? name : prefix + "." + name;
                Map<String, Object> propSchema = mapOf(pe.getValue());
                String type = typeSignature(propSchema, components, 0, new HashSet<>());
                if (type.isEmpty()) type = "object";
                boolean req = reqList.contains(name);
                out.putIfAbsent(path, new ApiAssetModels.FieldContract(path, type, req));
                flattenInto(propSchema, components, path, req, depth + 1, stack, out);
            }
            return;
        }
        Map<String, Object> items = mapOf(schema.get("items"));
        if (!items.isEmpty()) {
            flattenInto(items, components, prefix.isEmpty() ? "[]" : prefix + "[]", false, depth + 1, stack, out);
        }
    }

    private void applySemanticDiff(ApiAssetModels.DiffResult diff, StoredSnapshot a, StoredSnapshot b) {
        List<ApiAssetModels.SemanticChange> all = new ArrayList<>();
        for (String key : diff.getRemovedEndpoints()) {
            all.add(changeFromKey("breaking", key, "endpoint_removed", "接口已删除", "", ""));
        }
        for (String key : diff.getAddedEndpoints()) {
            all.add(changeFromKey("non-breaking", key, "endpoint_added", "新增接口", "", ""));
        }
        Map<String, ApiAssetModels.EndpointContract> ac = a.getContracts() == null
                ? Collections.emptyMap() : a.getContracts();
        Map<String, ApiAssetModels.EndpointContract> bc = b.getContracts() == null
                ? Collections.emptyMap() : b.getContracts();
        for (String key : diff.getChangedEndpoints()) {
            ApiAssetModels.EndpointContract ca = ac.get(key);
            ApiAssetModels.EndpointContract cb = bc.get(key);
            if (ca == null || cb == null) continue;
            compareContracts(key, ca, cb, all);
        }
        Map<String, ApiAssetModels.ModelAsset> am = new LinkedHashMap<>();
        if (a.getModels() != null) for (ApiAssetModels.ModelAsset m : a.getModels()) am.put(modelKey(m), m);
        Map<String, ApiAssetModels.ModelAsset> bm = new LinkedHashMap<>();
        if (b.getModels() != null) for (ApiAssetModels.ModelAsset m : b.getModels()) bm.put(modelKey(m), m);
        for (Map.Entry<String, ApiAssetModels.ModelAsset> en : bm.entrySet()) {
            ApiAssetModels.ModelAsset oldM = am.get(en.getKey());
            if (oldM == null) continue;
            Map<String, ApiAssetModels.ModelFieldAsset> oldF = new LinkedHashMap<>();
            if (oldM.getFields() != null) for (ApiAssetModels.ModelFieldAsset f : oldM.getFields()) oldF.put(f.getFieldName(), f);
            Map<String, ApiAssetModels.ModelFieldAsset> newF = new LinkedHashMap<>();
            if (en.getValue().getFields() != null) for (ApiAssetModels.ModelFieldAsset f : en.getValue().getFields()) newF.put(f.getFieldName(), f);
            String[] seg = splitKey(en.getKey());
            for (Map.Entry<String, ApiAssetModels.ModelFieldAsset> fe : oldF.entrySet()) {
                ApiAssetModels.ModelFieldAsset nf = newF.get(fe.getKey());
                if (nf == null) {
                    all.add(new ApiAssetModels.SemanticChange("breaking", seg[0], "MODEL", seg[1],
                            "model_field_removed", "模型删除字段 " + fe.getKey(),
                            nullToEmpty(fe.getValue().getType()), ""));
                } else if (!nullToEmpty(fe.getValue().getType()).equals(nullToEmpty(nf.getType()))) {
                    all.add(new ApiAssetModels.SemanticChange("breaking", seg[0], "MODEL", seg[1],
                            "model_field_type_changed", "模型字段类型变更 " + fe.getKey(),
                            nullToEmpty(fe.getValue().getType()), nullToEmpty(nf.getType())));
                }
            }
            for (Map.Entry<String, ApiAssetModels.ModelFieldAsset> fe : newF.entrySet()) {
                if (!oldF.containsKey(fe.getKey())) {
                    all.add(new ApiAssetModels.SemanticChange("non-breaking", seg[0], "MODEL", seg[1],
                            "model_field_added", "模型新增字段 " + fe.getKey(),
                            "", nullToEmpty(fe.getValue().getType())));
                }
            }
        }
        Collections.sort(all, Comparator.comparing((ApiAssetModels.SemanticChange c) -> "breaking".equals(c.getSeverity()) ? 0 : 1)
                .thenComparing(c -> nullToEmpty(c.getRepo()))
                .thenComparing(c -> nullToEmpty(c.getMethod()))
                .thenComparing(c -> nullToEmpty(c.getPath()))
                .thenComparing(c -> nullToEmpty(c.getKind())));
        for (ApiAssetModels.SemanticChange c : all) {
            if ("breaking".equals(c.getSeverity())) diff.getBreakingChanges().add(c);
            else diff.getNonBreakingChanges().add(c);
        }
    }

    private static String[] splitKey(String key) {
        String[] parts = nullToEmpty(key).split(" ", 3);
        String repo = parts.length > 0 ? parts[0] : "";
        String method = parts.length > 1 ? parts[1] : "";
        String path = parts.length > 2 ? parts[2] : "";
        return new String[]{repo, method, path};
    }

    private static ApiAssetModels.SemanticChange changeFromKey(String severity, String key, String kind,
                                                                String detail, String before, String after) {
        String[] seg = splitKey(key);
        return new ApiAssetModels.SemanticChange(severity, seg[0], seg[1], seg[2], kind, detail, before, after);
    }

    private void compareContracts(String key, ApiAssetModels.EndpointContract a,
                                  ApiAssetModels.EndpointContract b, List<ApiAssetModels.SemanticChange> out) {
        String[] seg = splitKey(key);
        String repo = seg[0], method = seg[1], path = seg[2];
        Map<String, ApiAssetModels.ParamContract> ap = new LinkedHashMap<>();
        for (ApiAssetModels.ParamContract p : a.getParameters()) ap.put(nullToEmpty(p.getIn()) + " " + nullToEmpty(p.getName()), p);
        Map<String, ApiAssetModels.ParamContract> bp = new LinkedHashMap<>();
        for (ApiAssetModels.ParamContract p : b.getParameters()) bp.put(nullToEmpty(p.getIn()) + " " + nullToEmpty(p.getName()), p);
        for (Map.Entry<String, ApiAssetModels.ParamContract> en : ap.entrySet()) {
            ApiAssetModels.ParamContract np = bp.get(en.getKey());
            ApiAssetModels.ParamContract op = en.getValue();
            if (np == null) {
                out.add(new ApiAssetModels.SemanticChange(op.isRequired() ? "breaking" : "non-breaking", repo, method, path,
                        "param_removed", "删除参数 " + en.getKey(), nullToEmpty(op.getType()), ""));
            } else {
                if (!nullToEmpty(op.getType()).equals(nullToEmpty(np.getType()))) {
                    out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                            "param_type_changed", "参数类型变更 " + en.getKey(),
                            nullToEmpty(op.getType()), nullToEmpty(np.getType())));
                }
                if (!op.isRequired() && np.isRequired()) {
                    out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                            "param_became_required", "参数变为必填 " + en.getKey(), "required=false", "required=true"));
                }
            }
        }
        for (Map.Entry<String, ApiAssetModels.ParamContract> en : bp.entrySet()) {
            if (ap.containsKey(en.getKey())) continue;
            ApiAssetModels.ParamContract np = en.getValue();
            out.add(new ApiAssetModels.SemanticChange(np.isRequired() ? "breaking" : "non-breaking", repo, method, path,
                    np.isRequired() ? "param_added_required" : "param_added",
                    "新增" + (np.isRequired() ? "必填" : "") + "参数 " + en.getKey(), "", nullToEmpty(np.getType())));
        }
        if (a.isHasRequestBody() && !b.isHasRequestBody()) {
            out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                    "request_body_removed", "请求体被移除", a.getRequestRootType(), ""));
        } else if (!a.isHasRequestBody() && b.isHasRequestBody()) {
            out.add(new ApiAssetModels.SemanticChange(b.isRequestBodyRequired() ? "breaking" : "non-breaking",
                    repo, method, path, "request_body_added", "新增请求体", "", b.getRequestRootType()));
        } else if (a.isHasRequestBody() && b.isHasRequestBody()) {
            if (!a.isRequestBodyRequired() && b.isRequestBodyRequired()) {
                out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                        "request_body_became_required", "请求体变为必填", "required=false", "required=true"));
            }
            if (!nullToEmpty(a.getRequestRootType()).equals(nullToEmpty(b.getRequestRootType()))) {
                out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                        "request_type_changed", "请求体类型变更",
                        a.getRequestRootType(), b.getRequestRootType()));
            }
            compareFields("request", repo, method, path, a.getRequestFields(), b.getRequestFields(), out);
        }
        Set<String> oldCodes = new LinkedHashSet<>(a.getResponseCodes());
        Set<String> newCodes = new LinkedHashSet<>(b.getResponseCodes());
        for (String code : oldCodes) {
            if (!newCodes.contains(code)) {
                out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                        "response_code_removed", "响应状态码被移除 " + code, code, ""));
            }
        }
        for (String code : newCodes) {
            if (!oldCodes.contains(code)) {
                out.add(new ApiAssetModels.SemanticChange("non-breaking", repo, method, path,
                        "response_code_added", "新增响应状态码 " + code, "", code));
            }
        }
        if (!nullToEmpty(a.getResponseStatus()).isEmpty() && !nullToEmpty(b.getResponseStatus()).isEmpty()) {
            if (!nullToEmpty(a.getResponseRootType()).equals(nullToEmpty(b.getResponseRootType()))) {
                out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                        "response_type_changed", "响应类型变更",
                        a.getResponseRootType(), b.getResponseRootType()));
            }
            compareFields("response", repo, method, path, a.getResponseFields(), b.getResponseFields(), out);
        }
    }

    private void compareFields(String scope, String repo, String method, String path,
                               List<ApiAssetModels.FieldContract> oldFields,
                               List<ApiAssetModels.FieldContract> newFields,
                               List<ApiAssetModels.SemanticChange> out) {
        Map<String, ApiAssetModels.FieldContract> oldMap = new LinkedHashMap<>();
        for (ApiAssetModels.FieldContract f : oldFields) oldMap.put(f.getPath(), f);
        Map<String, ApiAssetModels.FieldContract> newMap = new LinkedHashMap<>();
        for (ApiAssetModels.FieldContract f : newFields) newMap.put(f.getPath(), f);
        String label = "request".equals(scope) ? "请求" : "响应";
        for (Map.Entry<String, ApiAssetModels.FieldContract> en : oldMap.entrySet()) {
            ApiAssetModels.FieldContract nf = newMap.get(en.getKey());
            ApiAssetModels.FieldContract of = en.getValue();
            if (nf == null) {
                out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                        scope + "_field_removed", label + "字段删除 " + en.getKey(),
                        nullToEmpty(of.getType()), ""));
            } else {
                if (!nullToEmpty(of.getType()).equals(nullToEmpty(nf.getType()))) {
                    out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                            scope + "_field_type_changed", label + "字段类型变更 " + en.getKey(),
                            nullToEmpty(of.getType()), nullToEmpty(nf.getType())));
                }
                if ("request".equals(scope) && !of.isRequired() && nf.isRequired()) {
                    out.add(new ApiAssetModels.SemanticChange("breaking", repo, method, path,
                            "request_field_became_required", label + "字段变为必填 " + en.getKey(),
                            "required=false", "required=true"));
                }
            }
        }
        for (Map.Entry<String, ApiAssetModels.FieldContract> en : newMap.entrySet()) {
            if (oldMap.containsKey(en.getKey())) continue;
            ApiAssetModels.FieldContract nf = en.getValue();
            boolean breaking = "request".equals(scope) && nf.isRequired();
            out.add(new ApiAssetModels.SemanticChange(breaking ? "breaking" : "non-breaking", repo, method, path,
                    scope + "_field_added" + (breaking ? "_required" : ""),
                    label + "新增" + (breaking ? "必填" : "") + "字段 " + en.getKey(),
                    "", nullToEmpty(nf.getType())));
        }
    }

    private static boolean pathMatches(String template, String actual) {
        if (template == null || actual == null) return false;
        String t = template.trim();
        String a = actual.trim();
        if (t.equals(a)) return true;
        if (t.endsWith("/") && a.equals(t.substring(0, t.length() - 1))) return true;
        if (a.endsWith("/") && t.equals(a.substring(0, a.length() - 1))) return true;
        StringBuilder regex = new StringBuilder("^");
        int i = 0;
        while (i < t.length()) {
            char c = t.charAt(i);
            if (c == '{') {
                int end = t.indexOf('}', i);
                if (end > i) {
                    regex.append("[^/]+");
                    i = end + 1;
                    continue;
                }
            }
            if ("\\.[]{}()*+-?^$|".indexOf(c) >= 0) regex.append('\\');
            regex.append(c);
            i++;
        }
        regex.append("/?$");
        try {
            return Pattern.compile(regex.toString()).matcher(a).matches();
        } catch (Exception e) {
            return false;
        }
    }

    public ApiAssetModels.ContractValidationResult validateContract(Map<String, Object> request) {
        ApiAssetModels.ContractValidationResult res = new ApiAssetModels.ContractValidationResult();
        Map<String, Object> req = request == null ? Collections.emptyMap() : request;
        String repo = trim(str(req.get("repo")));
        String method = trim(str(req.get("method"))).toUpperCase(Locale.ROOT);
        String path = trim(str(req.get("path")));
        if (method.isEmpty() || path.isEmpty()) {
            res.setMessage("需要提供 method 与 path");
            return res;
        }
        Snapshot snap = snapshot(false);
        String matchedKey = null;
        RawEndpoint raw = null;
        for (Map.Entry<String, RawEndpoint> en : snap.rawEndpoints.entrySet()) {
            RawEndpoint cand = en.getValue();
            if (!repo.isEmpty() && !repo.equals(cand.repo)) continue;
            if (!method.equalsIgnoreCase(cand.method)) continue;
            if (!pathMatches(cand.path, path)) continue;
            raw = cand;
            matchedKey = en.getKey();
            break;
        }
        res.setRepo(repo);
        res.setMethod(method);
        res.setPath(path);
        res.setMatched(raw != null);
        if (raw == null) {
            res.setMessage("未找到匹配的接口契约：" + (repo.isEmpty() ? "" : repo + " ") + method + " " + path);
            return res;
        }
        res.setRepo(raw.repo);
        res.setPath(raw.path);
        String status = trim(str(req.get("status")));
        if (status.isEmpty()) status = pickSuccessStatus(raw.responseSchemas);
        res.setStatus(status);
        boolean hasBodySchema = false;
        boolean requestOnly = req.get("requestBody") != null
                && !req.containsKey("body") && !req.containsKey("responseBody");
        if (!raw.responseSchemas.isEmpty() && !requestOnly) {
            Map<String, Object> respSchema = raw.responseSchemas.get(status);
            if (respSchema == null) {
                res.getErrors().add("响应状态码 " + status + " 未定义契约；已定义：" + raw.responseSchemas.keySet());
            } else {
                hasBodySchema = true;
                Object bodyObj = req.containsKey("body") ? req.get("body") : req.get("responseBody");
                JsonNode node = toJsonNode(bodyObj);
                if (node == null) {
                    res.getErrors().add("缺少响应体 body");
                } else {
                    validateNode(node, respSchema, raw.components, "$", res.getErrors(), 0);
                }
            }
        } else if (!requestOnly) {
            res.setMessage("该接口未定义响应 schema，跳过响应校验");
        }
        if (req.containsKey("requestBody") && req.get("requestBody") != null) {
            if (raw.requestSchema == null || raw.requestSchema.isEmpty()) {
                res.getErrors().add("该接口未定义请求体 schema");
            } else {
                validateNode(toJsonNode(req.get("requestBody")), raw.requestSchema, raw.components,
                        "$request", res.getErrors(), 0);
            }
        }
        ApiAssetModels.EndpointContract contract = snap.contracts.get(matchedKey);
        if (contract != null) {
            res.setCheckedRequestFields(contract.getRequestFields().size());
            res.setCheckedResponseFields(contract.getResponseFields().size());
        }
        res.setValid(res.getErrors().isEmpty());
        if (res.getErrors().isEmpty()) {
            res.setMessage(hasBodySchema ? "契约校验通过" : (res.getMessage().isEmpty() ? "契约校验通过" : res.getMessage()));
        } else {
            res.setMessage("发现 " + res.getErrors().size() + " 项契约不符");
        }
        return res;
    }

    private JsonNode toJsonNode(Object value) {
        if (value == null) return null;
        try {
            if (value instanceof String) {
                String s = ((String) value).trim();
                if (s.isEmpty()) return null;
                return objectMapper.readTree(s);
            }
            return objectMapper.valueToTree(value);
        } catch (Exception e) {
            return objectMapper.getNodeFactory().textNode(String.valueOf(value));
        }
    }

    @SuppressWarnings("unchecked")
    private void validateNode(JsonNode node, Map<String, Object> schema, Map<String, Object> components,
                              String path, List<String> errors, int depth) {
        if (schema == null || schema.isEmpty() || depth > 12 || errors.size() >= 50) return;
        if (node == null) node = objectMapper.getNodeFactory().nullNode();
        Map<String, Object> effective = resolveRef(schema, components);
        if (effective == schema && schema.get("$ref") != null) {
            errors.add(path + ": 无法解析 $ref " + schema.get("$ref"));
            return;
        }
        Object allOf = effective.get("allOf");
        if (allOf instanceof List) {
            for (Object sub : (List<?>) allOf) {
                validateNode(node, mapOf(sub), components, path, errors, depth + 1);
            }
        }
        if (node.isNull() && !Boolean.FALSE.equals(effective.get("nullable"))) return;
        String type = "";
        Object typeObj = effective.get("type");
        if (typeObj instanceof List) {
            List<Object> allowed = new ArrayList<>();
            for (Object to : (List<?>) typeObj) {
                String ts = str(to);
                if ("null".equals(ts)) {
                    if (node.isNull()) return;
                } else {
                    allowed.add(to);
                    if (type.isEmpty()) type = ts;
                }
            }
            if (!allowed.isEmpty() && !matchesAnyType(node, allowed)) {
                errors.add(path + ": 期望类型 " + allowed + "，实际 " + nodeType(node));
                return;
            }
        } else {
            type = str(typeObj);
            if (type.isEmpty() && effective.get("properties") instanceof Map) type = "object";
            if (!type.isEmpty() && !matchesType(node, type)) {
                errors.add(path + ": 期望类型 " + type + "，实际 " + nodeType(node));
                return;
            }
        }
        Object enumObj = effective.get("enum");
        if (enumObj instanceof List && !((List<?>) enumObj).isEmpty()) {
            boolean found = false;
            for (Object ev : (List<?>) enumObj) {
                if (node.asText().equals(str(ev))) {
                    found = true;
                    break;
                }
            }
            if (!found) errors.add(path + ": 值不在枚举范围 " + enumObj);
        }
        if (effective.get("const") != null && !node.asText().equals(str(effective.get("const")))) {
            errors.add(path + ": 值必须等于 " + effective.get("const"));
        }
        if (node.isObject()) {
            List<String> required = stringList(effective.get("required"));
            for (String req : required) {
                if (!node.has(req)) errors.add(path + "." + req + ": 缺少必填字段");
            }
            Map<String, Object> props = mapOf(effective.get("properties"));
            java.util.Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> fe = it.next();
                String name = fe.getKey();
                Map<String, Object> ps = mapOf(props.get(name));
                if (ps.isEmpty()) {
                    if (Boolean.FALSE.equals(effective.get("additionalProperties"))) {
                        errors.add(path + "." + name + ": 未在契约中定义的字段");
                    }
                    continue;
                }
                validateNode(fe.getValue(), ps, components, path + "." + name, errors, depth + 1);
            }
        } else if (node.isArray()) {
            Map<String, Object> items = mapOf(effective.get("items"));
            if (!items.isEmpty()) {
                for (int i = 0; i < node.size(); i++) {
                    validateNode(node.get(i), items, components, path + "[" + i + "]", errors, depth + 1);
                }
            }
            Object minItems = effective.get("minItems");
            if (minItems instanceof Number && node.size() < ((Number) minItems).intValue()) {
                errors.add(path + ": 数组元素个数应不少于 " + minItems);
            }
            Object maxItems = effective.get("maxItems");
            if (maxItems instanceof Number && node.size() > ((Number) maxItems).intValue()) {
                errors.add(path + ": 数组元素个数应不超过 " + maxItems);
            }
        } else if (node.isTextual()) {
            String text = node.asText();
            Object minLength = effective.get("minLength");
            if (minLength instanceof Number && text.length() < ((Number) minLength).intValue()) {
                errors.add(path + ": 字符串长度应不少于 " + minLength);
            }
            Object maxLength = effective.get("maxLength");
            if (maxLength instanceof Number && text.length() > ((Number) maxLength).intValue()) {
                errors.add(path + ": 字符串长度应不超过 " + maxLength);
            }
            Object pattern = effective.get("pattern");
            if (pattern instanceof String) {
                try {
                    if (!Pattern.compile((String) pattern).matcher(text).find()) {
                        errors.add(path + ": 不匹配正则 " + pattern);
                    }
                } catch (Exception ignored) {
                }
            }
        } else if (node.isNumber()) {
            Object min = effective.get("minimum");
            if (min instanceof Number && node.asDouble() < ((Number) min).doubleValue()) {
                errors.add(path + ": 数值应不小于 " + min);
            }
            Object max = effective.get("maximum");
            if (max instanceof Number && node.asDouble() > ((Number) max).doubleValue()) {
                errors.add(path + ": 数值应不超过 " + max);
            }
        }
    }

    private static boolean matchesAnyType(JsonNode node, List<Object> types) {
        for (Object t : types) {
            if (matchesType(node, str(t))) return true;
        }
        return false;
    }

    private static boolean matchesType(JsonNode node, String type) {
        if (type == null || type.isEmpty()) return true;
        switch (type) {
            case "object": return node.isObject();
            case "array": return node.isArray();
            case "string": return node.isTextual();
            case "integer": return node.isIntegralNumber();
            case "number": return node.isNumber();
            case "boolean": return node.isBoolean();
            case "null": return node.isNull();
            default: return true;
        }
    }

    private static String nodeType(JsonNode node) {
        if (node == null) return "null";
        if (node.isObject()) return "object";
        if (node.isArray()) return "array";
        if (node.isTextual()) return "string";
        if (node.isIntegralNumber()) return "integer";
        if (node.isNumber()) return "number";
        if (node.isBoolean()) return "boolean";
        if (node.isNull()) return "null";
        return node.getNodeType().name().toLowerCase(Locale.ROOT);
    }

    public ApiAssetModels.MockResult mock(String repo, String method, String actualPath, Integer statusOverride) {
        ApiAssetModels.MockResult res = new ApiAssetModels.MockResult();
        String m = trim(method).toUpperCase(Locale.ROOT);
        String p = normalizePath(actualPath);
        res.setRepo(trim(repo));
        res.setMethod(m);
        res.setPath(p);
        if (m.isEmpty() || trim(repo).isEmpty()) {
            res.setStatus(404);
            res.setMessage("Mock 路径需要包含仓库名与接口路径");
            res.setBody(mockError(res.getMessage()));
            return res;
        }
        Snapshot snap = snapshot(false);
        RawEndpoint matched = null;
        String matchedKey = null;
        for (Map.Entry<String, RawEndpoint> en : snap.rawEndpoints.entrySet()) {
            RawEndpoint cand = en.getValue();
            if (!trim(repo).equals(cand.repo)) continue;
            if (!m.equalsIgnoreCase(cand.method)) continue;
            if (!pathMatches(cand.path, p)) continue;
            matched = cand;
            matchedKey = en.getKey();
            break;
        }
        if (matched == null) {
            res.setStatus(404);
            res.setMessage("未找到可 Mock 的接口：" + trim(repo) + " " + m + " " + p);
            res.setBody(mockError(res.getMessage()));
            return res;
        }
        res.setMatched(true);
        res.setMatchedPath(matched.path);
        res.setRepo(matched.repo);
        res.setPath(matched.path);
        String code = "";
        if (statusOverride != null) {
            code = String.valueOf(statusOverride);
            if (!matched.responseSchemas.isEmpty() && !matched.responseSchemas.containsKey(code)) {
                res.setStatus(404);
                res.setMessage("该接口未定义响应状态码 " + code + "；已定义：" + matched.responseSchemas.keySet());
                res.setBody(mockError(res.getMessage()));
                return res;
            }
        } else {
            code = pickSuccessStatus(matched.responseSchemas);
        }
        int status = 200;
        try {
            if (!code.isEmpty()) status = Integer.parseInt(code);
        } catch (Exception ignored) {
        }
        res.setStatus(status);
        Map<String, Object> schema = matched.responseSchemas.get(code);
        if (schema == null || schema.isEmpty()) {
            res.setBody(new LinkedHashMap<String, Object>());
            res.setMessage("该接口未定义响应 schema，返回空对象");
            return res;
        }
        Object sample = sampleFromSchema(schema, matched.components, 0, new HashSet<>());
        res.setBody(sample == null ? new LinkedHashMap<String, Object>() : sample);
        res.setMessage("已按契约生成 Mock 响应");
        return res;
    }

    private static Map<String, Object> mockError(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        return body;
    }

    private Object sampleFromSchema(Map<String, Object> schema, Map<String, Object> components,
                                    int depth, Set<String> stack) {
        if (schema == null || schema.isEmpty() || depth > 8) return new LinkedHashMap<String, Object>();
        Object refObj = schema.get("$ref");
        if (refObj != null) {
            String name = str(refObj);
            name = name.substring(name.lastIndexOf('/') + 1);
            if (!stack.add(name)) return new LinkedHashMap<String, Object>();
            try {
                return sampleFromSchema(resolveRef(schema, components), components, depth + 1, stack);
            } finally {
                stack.remove(name);
            }
        }
        if (schema.containsKey("example")) return schema.get("example");
        if (schema.containsKey("default")) return schema.get("default");
        Object enumVal = schema.get("enum");
        if (enumVal instanceof List && !((List<?>) enumVal).isEmpty()) return ((List<?>) enumVal).get(0);
        Object allOf = schema.get("allOf");
        if (allOf instanceof List) {
            Map<String, Object> merged = new LinkedHashMap<>();
            for (Object sub : (List<?>) allOf) {
                Object s = sampleFromSchema(mapOf(sub), components, depth + 1, stack);
                if (s instanceof Map) merged.putAll((Map<String, Object>) s);
            }
            Object own = sampleObjectOrType(schema, components, depth, stack);
            if (own instanceof Map) merged.putAll((Map<String, Object>) own);
            return merged.isEmpty() ? own : merged;
        }
        for (String key : new String[]{"oneOf", "anyOf"}) {
            Object alts = schema.get(key);
            if (alts instanceof List && !((List<?>) alts).isEmpty()) {
                return sampleFromSchema(mapOf(((List<?>) alts).get(0)), components, depth + 1, stack);
            }
        }
        return sampleObjectOrType(schema, components, depth, stack);
    }

    @SuppressWarnings("unchecked")
    private Object sampleObjectOrType(Map<String, Object> schema, Map<String, Object> components,
                                      int depth, Set<String> stack) {
        String type = "";
        Object typeObj = schema.get("type");
        if (typeObj instanceof List) {
            for (Object to : (List<?>) typeObj) {
                String ts = str(to);
                if (!ts.isEmpty() && !"null".equals(ts)) {
                    type = ts;
                    break;
                }
            }
        } else {
            type = str(typeObj);
        }
        if (type.isEmpty()) {
            if (schema.get("properties") instanceof Map) type = "object";
            else if (schema.get("items") instanceof Map) type = "array";
            else return new LinkedHashMap<String, Object>();
        }
        switch (type) {
            case "object": {
                Map<String, Object> out = new LinkedHashMap<>();
                Map<String, Object> props = mapOf(schema.get("properties"));
                for (Map.Entry<String, Object> pe : props.entrySet()) {
                    out.put(pe.getKey(), sampleFromSchema(mapOf(pe.getValue()), components, depth + 1, stack));
                }
                if (props.isEmpty() && schema.get("additionalProperties") instanceof Map) {
                    Map<String, Object> ap = mapOf(schema.get("additionalProperties"));
                    if (!ap.isEmpty()) out.put("key", sampleFromSchema(ap, components, depth + 1, stack));
                }
                return out;
            }
            case "array": {
                List<Object> out = new ArrayList<>();
                Map<String, Object> items = mapOf(schema.get("items"));
                if (!items.isEmpty()) out.add(sampleFromSchema(items, components, depth + 1, stack));
                return out;
            }
            case "integer":
                return 0;
            case "number":
                return 0.0;
            case "boolean":
                return true;
            case "null":
                return null;
            default: {
                String format = str(schema.get("format"));
                if ("date".equals(format)) return "2026-01-01";
                if ("date-time".equals(format)) return "2026-01-01T00:00:00Z";
                if ("uuid".equals(format)) return "00000000-0000-0000-0000-000000000000";
                if ("email".equals(format)) return "user@example.com";
                if ("uri".equals(format) || "url".equals(format)) return "https://example.com";
                if ("binary".equals(format) || "byte".equals(format)) return "";
                return "string";
            }
        }
    }

    public ApiAssetModels.SecurityReport securityReport(String repoFilter) {
        String repo = trim(repoFilter);
        ApiAssetModels.SecurityReport report = new ApiAssetModels.SecurityReport();
        report.setGeneratedAt(Instant.now().toString());
        report.setRepo(repo);
        report.setScope(repo.isEmpty() ? "all" : "repo");
        Snapshot snap = snapshot(false);
        List<ApiAssetModels.EndpointAsset> endpoints = new ArrayList<>();
        for (ApiAssetModels.EndpointAsset e : snap.endpoints) {
            if (repo.isEmpty() || repo.equals(e.getRepo())) endpoints.add(e);
        }
        report.setTotalEndpoints(endpoints.size());

        Set<String> scopedRepos = new LinkedHashSet<>();
        for (ApiAssetModels.EndpointAsset e : endpoints) if (e.getRepo() != null) scopedRepos.add(e.getRepo());
        if (!repo.isEmpty()) scopedRepos.add(repo);
        if (scopedRepos.isEmpty() && snap.overview.getRepos() != null) {
            for (ApiAssetModels.RepoAsset r : snap.overview.getRepos()) if (r.getName() != null) scopedRepos.add(r.getName());
        }

        List<String> noSchemeRepos = new ArrayList<>();
        for (String r : scopedRepos) {
            Map<String, Object> schemes = snap.securitySchemesByRepo.get(r);
            if (schemes == null || schemes.isEmpty()) noSchemeRepos.add(r);
        }
        addSecurityCheck(report, "security-schemes", "认证授权", "OpenAPI 声明安全方案", "high",
                noSchemeRepos.isEmpty() ? "pass" : "fail",
                noSchemeRepos.isEmpty() ? "纳入范围的仓库均声明了 securitySchemes"
                        : "以下仓库的 OpenAPI 未声明 components.securitySchemes，无法从文档判断认证方式",
                "在各仓 OpenAPI 的 components.securitySchemes 中声明认证方案，并在接口上标注 security",
                noSchemeRepos.size(), noSchemeRepos);

        List<String> unsecured = new ArrayList<>();
        Pattern sensitivePath = Pattern.compile("(?i).*(actuator|/admin|/internal|/debug|/env|/swagger|/v2/api-docs|/v3/api-docs|/openapi|/druid|/jolokia|/heapdump|/console|/manage).*");
        List<String> riskyPaths = new ArrayList<>();
        List<String> sensitiveResponse = new ArrayList<>();
        List<String> sensitiveRequest = new ArrayList<>();
        List<String> unvalidated = new ArrayList<>();
        List<String> weakIdempotent = new ArrayList<>();
        Pattern sensitiveField = Pattern.compile("(?i).*(password|passwd|pwd|secret|token|apikey|api_key|accesskey|privatekey|credential|idcard|id_card|bankcard|bank_card).*");
        for (ApiAssetModels.EndpointAsset e : endpoints) {
            String key = endpointKeyFor(e);
            RawEndpoint raw = snap.rawEndpoints.get(key);
            String epLabel = nullToEmpty(e.getRepo()) + " " + nullToEmpty(e.getMethod()) + " " + nullToEmpty(e.getPath());
            boolean secured = raw != null && raw.secured;
            if (!secured && unsecured.size() < 20) unsecured.add(epLabel);
            if (!secured) {
                // keep counting below via separate counter
            }
            if (e.getPath() != null && sensitivePath.matcher(e.getPath()).matches() && riskyPaths.size() < 20) {
                riskyPaths.add(epLabel + (secured ? "" : " (未声明鉴权)"));
            }
            if (raw != null) {
                for (ApiAssetModels.FieldContract f : flattenSchema(firstResponseSchema(raw), raw.components)) {
                    if (sensitiveField.matcher(f.getPath()).matches() && sensitiveResponse.size() < 20) {
                        sensitiveResponse.add(epLabel + " -> " + f.getPath() + " : " + f.getType());
                    }
                }
                for (ApiAssetModels.FieldContract f : flattenSchema(raw.requestSchema, raw.components)) {
                    if (sensitiveField.matcher(f.getPath()).matches() && sensitiveRequest.size() < 20) {
                        sensitiveRequest.add(epLabel + " -> " + f.getPath() + " : " + f.getType());
                    }
                }
            }
            if ((e.getParameterCount() > 0 || e.isHasRequestBody()) && raw != null && !raw.hasInputConstraints && unvalidated.size() < 20) {
                unvalidated.add(epLabel);
            }
            String m = nullToEmpty(e.getMethod()).toUpperCase(Locale.ROOT);
            if (("PUT".equals(m) || "DELETE".equals(m)) && !Boolean.TRUE.equals(e.getIdempotent()) && weakIdempotent.size() < 20) {
                weakIdempotent.add(epLabel + (e.getIdempotent() == null ? " (未标注)" : " (标注为非幂等)"));
            }
        }
        int unsecuredCount = 0;
        for (ApiAssetModels.EndpointAsset e : endpoints) {
            RawEndpoint raw = snap.rawEndpoints.get(endpointKeyFor(e));
            if (raw == null || !raw.secured) unsecuredCount++;
        }
        addSecurityCheck(report, "endpoint-auth", "认证授权", "接口声明访问控制", "high",
                unsecuredCount == 0 ? "pass" : "fail",
                unsecuredCount == 0 ? "所有接口均声明了 security 要求"
                        : unsecuredCount + " 个接口未声明 security（OpenAPI 未表达访问控制）",
                "为受保护接口补充 security 声明；内部接口也应明确鉴权策略或放在内部网关后",
                unsecuredCount, unsecured);

        int riskyCount = 0;
        for (ApiAssetModels.EndpointAsset e : endpoints) {
            if (e.getPath() != null && sensitivePath.matcher(e.getPath()).matches()) riskyCount++;
        }
        addSecurityCheck(report, "sensitive-routes", "暴露面", "管理与调试路由暴露", "high",
                riskyCount == 0 ? "pass" : "fail",
                riskyCount == 0 ? "未发现 actuator/admin/internal/debug 等敏感路由"
                        : "发现 " + riskyCount + " 个管理/调试/文档类敏感路由",
                "生产环境关闭或网关拦截 actuator/swagger/admin 等路由；确需保留时加强认证与限流",
                riskyCount, riskyPaths);

        addSecurityCheck(report, "sensitive-response-fields", "敏感信息", "响应中的敏感字段", "high",
                sensitiveResponse.isEmpty() ? "pass" : "fail",
                sensitiveResponse.isEmpty() ? "响应 schema 中未发现 password/token/secret 等敏感字段"
                        : "响应 schema 中发现 password/token/secret 等敏感字段",
                "响应 DTO 中移除口令/密钥/token 等字段，或统一脱敏（只返回掩码）",
                sensitiveResponse.size(), sensitiveResponse);

        addSecurityCheck(report, "sensitive-request-fields", "敏感信息", "请求中的敏感字段", "medium",
                sensitiveRequest.isEmpty() ? "pass" : "warn",
                sensitiveRequest.isEmpty() ? "请求 schema 中未发现敏感字段"
                        : "请求 schema 中包含 password/token/secret 等敏感字段",
                "确保敏感入参走 HTTPS、日志脱敏，并使用安全的存储/校验方式",
                sensitiveRequest.size(), sensitiveRequest);

        int unvalidatedCount = 0;
        for (ApiAssetModels.EndpointAsset e : endpoints) {
            RawEndpoint raw = snap.rawEndpoints.get(endpointKeyFor(e));
            if ((e.getParameterCount() > 0 || e.isHasRequestBody()) && raw != null && !raw.hasInputConstraints) {
                unvalidatedCount++;
            }
        }
        addSecurityCheck(report, "input-validation", "输入校验", "入参校验约束覆盖", "medium",
                unvalidatedCount == 0 ? "pass" : "warn",
                unvalidatedCount == 0 ? "所有带参数的接口都声明了校验约束"
                        : unvalidatedCount + " 个带参数/请求体的接口缺少 required/pattern/min/max 等约束",
                "为入参补充 jakarta 校验注解或 schema 约束（@NotNull/@Size/@Pattern/@Min/@Max/枚举）",
                unvalidatedCount, unvalidated);

        int weakIdemCount = 0;
        for (ApiAssetModels.EndpointAsset e : endpoints) {
            String m = nullToEmpty(e.getMethod()).toUpperCase(Locale.ROOT);
            if (("PUT".equals(m) || "DELETE".equals(m)) && !Boolean.TRUE.equals(e.getIdempotent())) weakIdemCount++;
        }
        addSecurityCheck(report, "idempotency", "幂等性", "PUT/DELETE 幂等语义标注", "medium",
                weakIdemCount == 0 ? "pass" : "warn",
                weakIdemCount == 0 ? "PUT/DELETE 接口均标注为幂等"
                        : weakIdemCount + " 个 PUT/DELETE 接口未标注幂等或标注为非幂等",
                "用 @BizMethod/@BizApi 明确幂等语义，并对重复提交做幂等键/去重保护",
                weakIdemCount, weakIdempotent);

        addSecurityCheck(report, "transport-https", "传输安全", "HTTPS 与证书", "high", "manual",
                "OpenAPI 无法判断实际部署是否启用 HTTPS", "生产入口强制 HTTPS，关闭明文 HTTP 或做 301 跳转", 0,
                Collections.emptyList());
        addSecurityCheck(report, "cors", "浏览器安全", "CORS 白名单", "medium", "manual",
                "OpenAPI 无法判断 CORS 配置", "只允许可信 Origin；避免 Access-Control-Allow-Origin: * 搭配凭据", 0,
                Collections.emptyList());
        addSecurityCheck(report, "rate-limit", "可用性", "限流与防刷", "medium", "manual",
                "OpenAPI 无法判断限流策略", "登录/查询/写接口按用户或 IP 限流，并配置熔断与超时", 0,
                Collections.emptyList());
        addSecurityCheck(report, "error-masking", "敏感信息", "错误响应脱敏", "medium", "manual",
                "OpenAPI 无法判断异常栈与内部错误是否外泄", "统一错误响应格式，屏蔽堆栈、SQL、内部主机名与路径", 0,
                Collections.emptyList());
        addSecurityCheck(report, "audit-log", "审计", "安全审计日志", "medium", "manual",
                "OpenAPI 无法判断是否记录操作日志", "对登录、授权变更、敏感数据访问记录审计日志并脱敏", 0,
                Collections.emptyList());
        report.getNotes().add("本报告基于各仓 OpenAPI 契约的静态推断，不代替渗透测试与运行时安全检查。");
        return report;
    }

    private static Map<String, Object> firstResponseSchema(RawEndpoint raw) {
        String status = pickSuccessStatus(raw.responseSchemas);
        if (!status.isEmpty()) return raw.responseSchemas.get(status);
        for (Map<String, Object> s : raw.responseSchemas.values()) {
            if (s != null && !s.isEmpty()) return s;
        }
        return Collections.emptyMap();
    }

    private static void addSecurityCheck(ApiAssetModels.SecurityReport report, String id, String category,
                                         String title, String severity, String status, String description,
                                         String remediation, int count, List<String> evidence) {
        ApiAssetModels.SecurityCheckItem item = new ApiAssetModels.SecurityCheckItem();
        item.setId(id);
        item.setCategory(category);
        item.setTitle(title);
        item.setSeverity(severity);
        item.setStatus(status);
        item.setDescription(description);
        item.setRemediation(remediation);
        item.setCount(count);
        item.setEvidence(evidence == null ? new ArrayList<>() : new ArrayList<>(evidence));
        report.getChecks().add(item);
        switch (status) {
            case "pass": report.setPassCount(report.getPassCount() + 1); break;
            case "fail": report.setFailCount(report.getFailCount() + 1); break;
            case "warn": report.setWarnCount(report.getWarnCount() + 1); break;
            default: report.setManualCount(report.getManualCount() + 1); break;
        }
    }

    private static boolean opHasConstraints(Map<String, Object> op, Map<String, Object> components) {
        for (Object po : listOf(op.get("parameters"))) {
            Map<String, Object> p = mapOf(po);
            if (bool(p.get("required"))) return true;
            Map<String, Object> ps = mapOf(p.get("schema"));
            if (!ps.isEmpty()) {
                if (schemaHasConstraints(ps, components, 0)) return true;
            } else if (schemaHasConstraints(p, components, 0)) {
                return true;
            }
        }
        return false;
    }

    private static boolean schemaHasConstraints(Map<String, Object> schema, Map<String, Object> components, int depth) {
        if (schema == null || schema.isEmpty() || depth > 6) return false;
        if (schema.get("$ref") != null) {
            return schemaHasConstraints(resolveRef(schema, components), components, depth + 1);
        }
        for (String k : new String[]{"pattern", "minimum", "maximum", "minLength", "maxLength",
                "minItems", "maxItems", "enum", "format", "const"}) {
            if (schema.get(k) != null) return true;
        }
        if (schema.get("required") instanceof List && !((List<?>) schema.get("required")).isEmpty()) return true;
        if (schema.get("allOf") instanceof List) {
            for (Object sub : (List<?>) schema.get("allOf")) {
                if (schemaHasConstraints(mapOf(sub), components, depth + 1)) return true;
            }
        }
        Map<String, Object> props = mapOf(schema.get("properties"));
        for (Object pv : props.values()) {
            if (schemaHasConstraints(mapOf(pv), components, depth + 1)) return true;
        }
        Map<String, Object> items = mapOf(schema.get("items"));
        if (!items.isEmpty() && schemaHasConstraints(items, components, depth + 1)) return true;
        return false;
    }


    private ApiAssetModels.HistoryEntry findHistory(List<ApiAssetModels.HistoryEntry> entries, String id) {
        for (ApiAssetModels.HistoryEntry e : entries) {
            if (id.equals(e.getId())) return e;
        }
        return null;
    }

    private String safeId(String id) {
        String s = trim(id);
        return s.matches("[0-9A-Za-z_-]+") ? s : "";
    }

    private Path historyDir() {
        String configured = trim(props.getHistoryDir());
        if (!configured.isEmpty()) return Paths.get(configured);
        return Paths.get(System.getProperty("java.io.tmpdir"), "z-meta-asset-history");
    }

    private void sanitize(Snapshot snapshot) {
        if (props.isExposeInternal() || snapshot == null || snapshot.overview == null) return;
        ApiAssetModels.DiscoveryInfo d = snapshot.overview.getDiscovery();
        if (d != null) {
            d.setNamingServerAddr("");
            if (d.isNamingFailed()) d.setNamingError("命名中心不可达");
        }
        if (snapshot.overview.getRepos() != null) {
            for (ApiAssetModels.RepoAsset r : snapshot.overview.getRepos()) {
                r.setBaseUrl("");
                r.setSpecUrl("");
                r.setGitCommit("");
                r.setGitBranch("");
                if (r.getError() != null && !r.getError().isEmpty()) r.setError("拉取失败（详情已脱敏）");
            }
        }
    }

    private void persistSnapshot(Snapshot snapshot) {
        if (!props.isHistoryEnabled()) return;
        String signature = snapshotSignature(snapshot);
        synchronized (historyLock) {
            try {
                Path dir = historyDir();
                Files.createDirectories(dir);
                String latest = latestStoredSignature(dir);
                if (signature.equals(latest)) {
                    lastHistorySignature = signature;
                    return;
                }
                long now = System.currentTimeMillis();
                String id = String.valueOf(now);
                while (Files.exists(dir.resolve("snapshot-" + id + ".json"))) {
                    now++;
                    id = String.valueOf(now);
                }
                StoredSnapshot stored = new StoredSnapshot();
                stored.setId(id);
                stored.setOverview(snapshot.overview);
                stored.setEndpoints(snapshot.endpoints);
                stored.setModels(snapshot.models);
                stored.setContracts(snapshot.contracts);
                stored.setSignature(signature);
                writeAtomic(dir.resolve("snapshot-" + id + ".json"), stored);

                ApiAssetModels.HistoryEntry meta = new ApiAssetModels.HistoryEntry();
                meta.setId(id);
                meta.setGeneratedAt(snapshot.overview.getGeneratedAt());
                meta.setCreatedAt(now);
                meta.setRepoCount(snapshot.overview.getSummary().getRepoCount());
                meta.setEndpointCount(snapshot.overview.getSummary().getEndpointCount());
                meta.setModelCount(snapshot.overview.getSummary().getModelCount());
                writeAtomic(dir.resolve("snapshot-" + id + ".meta.json"), meta);
                lastHistorySignature = signature;
                pruneHistory(dir);
            } catch (Exception ignored) {
                // 历史快照属于旁路能力，落盘失败不影响资产实时归纳
            }
        }
    }

    private void writeAtomic(Path target, Object value) throws Exception {
        Path tmp = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), value);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private void pruneHistory(Path dir) {
        int limit = Math.max(1, props.getHistoryLimit());
        List<Path> metas = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "snapshot-*.meta.json")) {
            for (Path p : stream) metas.add(p);
        } catch (Exception e) {
            return;
        }
        metas.sort(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed());
        for (int i = limit; i < metas.size(); i++) {
            Path meta = metas.get(i);
            String fname = meta.getFileName().toString();
            String id = fname.substring("snapshot-".length(), fname.length() - ".meta.json".length());
            try {
                Files.deleteIfExists(meta);
                Files.deleteIfExists(dir.resolve("snapshot-" + id + ".json"));
            } catch (Exception ignored) {
            }
        }
    }

    private String latestStoredSignature(Path dir) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "snapshot-*.json")) {
            Path latest = null;
            for (Path p : stream) {
                String n = p.getFileName().toString();
                if (n.endsWith(".meta.json")) continue;
                if (latest == null || n.compareTo(latest.getFileName().toString()) > 0) latest = p;
            }
            if (latest == null) return null;
            StoredSnapshot stored = objectMapper.readValue(latest.toFile(), StoredSnapshot.class);
            return stored.getSignature();
        } catch (Exception e) {
            return null;
        }
    }

    private StoredSnapshot loadStored(String id) {
        if (!id.matches("[0-9A-Za-z_-]+")) return null;
        Path file = historyDir().resolve("snapshot-" + id + ".json");
        if (!Files.isRegularFile(file)) return null;
        synchronized (historyLock) {
            try {
                return objectMapper.readValue(file.toFile(), StoredSnapshot.class);
            } catch (Exception e) {
                return null;
            }
        }
    }

    private String snapshotSignature(Snapshot s) {
        List<String> lines = new ArrayList<>();
        if (s.overview != null && s.overview.getRepos() != null) {
            for (ApiAssetModels.RepoAsset r : s.overview.getRepos()) {
                lines.add("R|" + r.getName() + '|' + r.getStatus() + '|'
                        + nullToEmpty(r.getVersion()) + '|' + nullToEmpty(r.getGitCommit())
                        + '|' + r.getEndpointCount() + '|' + r.getModelCount()
                        + '|' + r.getCauseCount() + '|' + r.getBizMethodCount());
            }
        }
        for (ApiAssetModels.EndpointAsset e : s.endpoints) {
            lines.add("E|" + endpointKey(e) + '|' + endpointFingerprint(e));
        }
        for (ApiAssetModels.ModelAsset m : s.models) {
            lines.add("M|" + modelKey(m) + '|' + modelFingerprint(m));
        }
        Collections.sort(lines);
        String content = String.join("\n", lines);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return content.hashCode() + "";
        }
    }

    private String endpointKey(ApiAssetModels.EndpointAsset e) {
        return nullToEmpty(e.getRepo()) + " " + nullToEmpty(e.getMethod()) + " " + nullToEmpty(e.getPath());
    }

    private String endpointFingerprint(ApiAssetModels.EndpointAsset e) {
        List<String> tags = e.getTags() == null ? Collections.emptyList() : e.getTags();
        return nullToEmpty(e.getSummary()) + "|" + nullToEmpty(e.getDescription()) + "|"
                + nullToEmpty(e.getOperationType()) + "|" + e.isDeprecated() + "|"
                + e.getIdempotent() + "|" + e.getParameterCount() + "|" + e.isHasRequestBody() + "|"
                + String.join(",", tags) + "|"
                + String.join(",", e.getResponseCodes() == null ? Collections.emptyList() : e.getResponseCodes());
    }

    private String modelKey(ApiAssetModels.ModelAsset m) {
        return nullToEmpty(m.getRepo()) + " " + nullToEmpty(m.getCode());
    }

    private String modelFingerprint(ApiAssetModels.ModelAsset m) {
        StringBuilder sb = new StringBuilder();
        sb.append(nullToEmpty(m.getName())).append('|').append(nullToEmpty(m.getModule())).append('|')
                .append(nullToEmpty(m.getDescription())).append('|').append(m.getFieldCount());
        if (m.getFields() != null) {
            for (ApiAssetModels.ModelFieldAsset f : m.getFields()) {
                sb.append('|').append(nullToEmpty(f.getFieldName())).append(':').append(nullToEmpty(f.getType()))
                        .append(':').append(nullToEmpty(f.getRefModel())).append(':').append(nullToEmpty(f.getDictCode()))
                        .append(':').append(nullToEmpty(f.getDescription()));
            }
        }
        return sb.toString();
    }

    public static final class StoredSnapshot {
        private String id;
        private String signature;
        private ApiAssetModels.Overview overview;
        private List<ApiAssetModels.EndpointAsset> endpoints = new ArrayList<>();
        private List<ApiAssetModels.ModelAsset> models = new ArrayList<>();
        private Map<String, ApiAssetModels.EndpointContract> contracts = new LinkedHashMap<>();

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getSignature() { return signature; }
        public void setSignature(String signature) { this.signature = signature; }
        public ApiAssetModels.Overview getOverview() { return overview; }
        public void setOverview(ApiAssetModels.Overview overview) { this.overview = overview; }
        public List<ApiAssetModels.EndpointAsset> getEndpoints() { return endpoints; }
        public void setEndpoints(List<ApiAssetModels.EndpointAsset> endpoints) {
            this.endpoints = endpoints == null ? new ArrayList<>() : endpoints;
        }
        public List<ApiAssetModels.ModelAsset> getModels() { return models; }
        public void setModels(List<ApiAssetModels.ModelAsset> models) {
            this.models = models == null ? new ArrayList<>() : models;
        }
        public Map<String, ApiAssetModels.EndpointContract> getContracts() { return contracts; }
        public void setContracts(Map<String, ApiAssetModels.EndpointContract> contracts) {
            this.contracts = contracts == null ? new LinkedHashMap<>() : contracts;
        }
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
        return StringUtil.nullToEmpty(StringUtil.toString(o));
    }

    private static String trim(String s) {
        return StringUtil.trimToEmpty(s);
    }

    private static String nullToEmpty(String s) {
        return StringUtil.nullToEmpty(s);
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
        List<String> candidateBaseUrls = new ArrayList<>();
    }

    private static final class ParsedRepo {
        final ApiAssetModels.RepoAsset repo;
        final List<ApiAssetModels.EndpointAsset> endpoints = new ArrayList<>();
        final List<ApiAssetModels.ModelAsset> models = new ArrayList<>();
        final Map<String, RawEndpoint> rawEndpoints = new LinkedHashMap<>();
        final Map<String, ApiAssetModels.EndpointContract> contracts = new LinkedHashMap<>();
        Map<String, Object> securitySchemes = new LinkedHashMap<>();

        ParsedRepo(ApiAssetModels.RepoAsset repo) {
            this.repo = repo;
        }
    }

    private static final class RawEndpoint {
        String repo;
        String method;
        String path;
        Map<String, Object> requestSchema = new LinkedHashMap<>();
        Map<String, Object> requestBodySchema = new LinkedHashMap<>();
        boolean requestBodyRequired;
        Map<String, Map<String, Object>> responseSchemas = new LinkedHashMap<>();
        Map<String, Object> components = new LinkedHashMap<>();
        boolean secured;
        boolean hasInputConstraints;
    }

    private static final class Snapshot {
        final ApiAssetModels.Overview overview;
        final List<ApiAssetModels.EndpointAsset> endpoints;
        final List<ApiAssetModels.ModelAsset> models;
        final Map<String, RawEndpoint> rawEndpoints;
        final Map<String, ApiAssetModels.EndpointContract> contracts;
        final Map<String, Map<String, Object>> securitySchemesByRepo;

        Snapshot(ApiAssetModels.Overview overview,
                 List<ApiAssetModels.EndpointAsset> endpoints,
                 List<ApiAssetModels.ModelAsset> models,
                 Map<String, RawEndpoint> rawEndpoints,
                 Map<String, ApiAssetModels.EndpointContract> contracts,
                 Map<String, Map<String, Object>> securitySchemesByRepo) {
            this.overview = overview;
            this.endpoints = endpoints;
            this.models = models;
            this.rawEndpoints = rawEndpoints == null ? new LinkedHashMap<>() : rawEndpoints;
            this.contracts = contracts == null ? new LinkedHashMap<>() : contracts;
            this.securitySchemesByRepo = securitySchemesByRepo == null ? new LinkedHashMap<>() : securitySchemesByRepo;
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
