package com.zifang.z.meta.web.asset;

import com.fasterxml.jackson.databind.DeserializationFeature;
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
            }
        }

        Map<String, Object> schemas = mapOf(mapOf(spec.get("components")).get("schemas"));
        if (schemas.isEmpty()) schemas = mapOf(spec.get("definitions"));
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
        List<String> candidateBaseUrls = new ArrayList<>();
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
