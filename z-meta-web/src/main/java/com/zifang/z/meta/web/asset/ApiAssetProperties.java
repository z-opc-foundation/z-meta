package com.zifang.z.meta.web.asset;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 跨仓 OpenAPI 资产感知配置。
 *
 * <pre>
 * z:
 *   meta:
 *     assets:
 *       enabled: true
 *       repos:                         # 显式登记的仓库地址，支持 name=http://host:port
 *         - z-opc-llm=http://127.0.0.1:8887
 *       include-self: true             # 把本进程的 OpenAPI 文档一起归纳
 *       naming-enabled: true           # 从 Z-Config 命名面自动感知所有已注册实例
 *       naming-server-addr:            # 留空时回退 z.config.server-addr
 *       naming-service-pattern:        # 可选服务名正则过滤，如 ^z-
 *       openapi-path: /api/meta/openapi.json
 *       cache-ttl-seconds: 30
 * </pre>
 */
@Component
@ConfigurationProperties(prefix = "z.meta.assets")
public class ApiAssetProperties {

    /** 是否启用跨仓资产感知. */
    private boolean enabled = true;

    /** 显式登记的仓库列表：裸 URL 或 name=URL；URL 可以是基地址或完整文档地址. */
    private List<String> repos = new ArrayList<>();

    /** 首选 OpenAPI 文档路径. */
    private String openapiPath = "/api/meta/openapi.json";

    /** 首选路径 404 时的兜底文档路径（兼容仍暴露 Swagger 端点的服务）. */
    private List<String> fallbackPaths = new ArrayList<>(Arrays.asList("/v3/api-docs", "/v2/api-docs"));

    /** 仓库自述路径. */
    private String repoInfoPath = "/api/meta/repo/info";

    /** 是否顺带读取 /api/meta/repo/info 补充制品名/git 信息. */
    private boolean fetchRepoInfo = true;

    /** 是否纳入本进程自产的 OpenAPI 文档. */
    private boolean includeSelf = true;

    /** 本进程自产文档是否按标签/包名拆分为各模块仓库条目（否则合并为单仓）. */
    private boolean splitSelfByModule = true;

    /** 本进程在资产台账里的显示名；留空取 z.repo.name / spring.application.name. */
    private String selfName = "";

    /** 是否从 Z-Config 命名面发现服务实例. */
    private boolean namingEnabled = true;

    /** Z-Config 服务地址；留空回退 z.config.server-addr，支持逗号分隔 failover. */
    private String namingServerAddr = "";

    /** 访问 Z-Config 命名接口的内部令牌；留空回退 z.config.internal-token / sso.internal-token. */
    private String namingInternalToken = "";

    /** 命名空间；留空取 z.config.namespace. */
    private String namingNamespace = "";

    /** 分组；留空取 DEFAULT_GROUP. */
    private String namingGroup = "";

    /** 可选服务名正则过滤；留空纳入全部已注册服务. */
    private String namingServicePattern = "";

    /** 命名实例默认协议（元数据未指定 scheme/secure 时使用）. */
    private String namingScheme = "http";

    /** 命名实例默认上下文路径（元数据未指定 contextPath 时使用）. */
    private String namingContextPath = "";

    /** 是否持久化资产快照供历史查看与对比. */
    private boolean historyEnabled = true;

    /** 快照存储目录；留空使用 ${java.io.tmpdir}/z-meta-asset-history. */
    private String historyDir = "";

    /** 保留的历史快照数量. */
    private int historyLimit = 30;

    /** 是否启用后台定时刷新快照. */
    private boolean scheduleEnabled = true;

    /** 后台定时刷新间隔（秒）. */
    private int refreshIntervalSeconds = 300;

    /** 对外返回时是否暴露 baseUrl/specUrl/git 等内部信息；默认脱敏. */
    private boolean exposeInternal = false;

    /** 聚合快照缓存时间（秒）. */
    private int cacheTtlSeconds = 30;

    /** 拉取单仓文档的连接超时（毫秒）. */
    private int connectTimeoutMs = 1500;

    /** 拉取单仓文档的读取超时（毫秒）. */
    private int readTimeoutMs = 4000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public List<String> getRepos() {
        return repos;
    }

    public void setRepos(List<String> repos) {
        this.repos = repos == null ? new ArrayList<>() : repos;
    }

    public String getOpenapiPath() {
        return openapiPath;
    }

    public void setOpenapiPath(String openapiPath) {
        this.openapiPath = openapiPath;
    }

    public List<String> getFallbackPaths() {
        return fallbackPaths;
    }

    public void setFallbackPaths(List<String> fallbackPaths) {
        this.fallbackPaths = fallbackPaths == null ? new ArrayList<>() : fallbackPaths;
    }

    public String getRepoInfoPath() {
        return repoInfoPath;
    }

    public void setRepoInfoPath(String repoInfoPath) {
        this.repoInfoPath = repoInfoPath;
    }

    public boolean isFetchRepoInfo() {
        return fetchRepoInfo;
    }

    public void setFetchRepoInfo(boolean fetchRepoInfo) {
        this.fetchRepoInfo = fetchRepoInfo;
    }

    public boolean isIncludeSelf() {
        return includeSelf;
    }

    public void setIncludeSelf(boolean includeSelf) {
        this.includeSelf = includeSelf;
    }

    public String getSelfName() {
        return selfName;
    }

    public void setSelfName(String selfName) {
        this.selfName = selfName;
    }

    public boolean isSplitSelfByModule() {
        return splitSelfByModule;
    }

    public void setSplitSelfByModule(boolean splitSelfByModule) {
        this.splitSelfByModule = splitSelfByModule;
    }

    public boolean isNamingEnabled() {
        return namingEnabled;
    }

    public void setNamingEnabled(boolean namingEnabled) {
        this.namingEnabled = namingEnabled;
    }

    public String getNamingServerAddr() {
        return namingServerAddr;
    }

    public void setNamingServerAddr(String namingServerAddr) {
        this.namingServerAddr = namingServerAddr;
    }

    public String getNamingInternalToken() {
        return namingInternalToken;
    }

    public void setNamingInternalToken(String namingInternalToken) {
        this.namingInternalToken = namingInternalToken;
    }

    public String getNamingNamespace() {
        return namingNamespace;
    }

    public void setNamingNamespace(String namingNamespace) {
        this.namingNamespace = namingNamespace;
    }

    public String getNamingGroup() {
        return namingGroup;
    }

    public void setNamingGroup(String namingGroup) {
        this.namingGroup = namingGroup;
    }

    public String getNamingServicePattern() {
        return namingServicePattern;
    }

    public void setNamingServicePattern(String namingServicePattern) {
        this.namingServicePattern = namingServicePattern;
    }

    public String getNamingScheme() {
        return namingScheme;
    }

    public void setNamingScheme(String namingScheme) {
        this.namingScheme = namingScheme;
    }

    public String getNamingContextPath() {
        return namingContextPath;
    }

    public void setNamingContextPath(String namingContextPath) {
        this.namingContextPath = namingContextPath;
    }

    public boolean isHistoryEnabled() {
        return historyEnabled;
    }

    public void setHistoryEnabled(boolean historyEnabled) {
        this.historyEnabled = historyEnabled;
    }

    public String getHistoryDir() {
        return historyDir;
    }

    public void setHistoryDir(String historyDir) {
        this.historyDir = historyDir;
    }

    public int getHistoryLimit() {
        return historyLimit;
    }

    public boolean isScheduleEnabled() { return scheduleEnabled; }
    public void setScheduleEnabled(boolean scheduleEnabled) { this.scheduleEnabled = scheduleEnabled; }
    public int getRefreshIntervalSeconds() { return refreshIntervalSeconds; }
    public void setRefreshIntervalSeconds(int refreshIntervalSeconds) { this.refreshIntervalSeconds = refreshIntervalSeconds; }
    public boolean isExposeInternal() { return exposeInternal; }
    public void setExposeInternal(boolean exposeInternal) { this.exposeInternal = exposeInternal; }

    public void setHistoryLimit(int historyLimit) {
        this.historyLimit = historyLimit;
    }

    public int getCacheTtlSeconds() {
        return cacheTtlSeconds;
    }

    public void setCacheTtlSeconds(int cacheTtlSeconds) {
        this.cacheTtlSeconds = cacheTtlSeconds;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(int readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }
}
