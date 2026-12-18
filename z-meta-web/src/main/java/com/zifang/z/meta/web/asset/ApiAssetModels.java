package com.zifang.z.meta.web.asset;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 跨仓 API 资产归纳的数据结构。
 */
public final class ApiAssetModels {

    private ApiAssetModels() {
    }

    /** 跨仓资产总览。 */
    public static class Overview {
        private String generatedAt;
        private Summary summary = new Summary();
        private Map<String, Integer> methods = new LinkedHashMap<>();
        private List<TagStat> tags = new ArrayList<>();
        private List<RepoAsset> repos = new ArrayList<>();
        private DiscoveryInfo discovery = new DiscoveryInfo();

        public String getGeneratedAt() { return generatedAt; }
        public void setGeneratedAt(String generatedAt) { this.generatedAt = generatedAt; }
        public Summary getSummary() { return summary; }
        public void setSummary(Summary summary) { this.summary = summary; }
        public Map<String, Integer> getMethods() { return methods; }
        public void setMethods(Map<String, Integer> methods) { this.methods = methods; }
        public List<TagStat> getTags() { return tags; }
        public void setTags(List<TagStat> tags) { this.tags = tags; }
        public List<RepoAsset> getRepos() { return repos; }
        public void setRepos(List<RepoAsset> repos) { this.repos = repos; }
        public DiscoveryInfo getDiscovery() { return discovery; }
        public void setDiscovery(DiscoveryInfo discovery) { this.discovery = discovery; }
    }

    /** 全局汇总数字。 */
    public static class Summary {
        private int repoCount;
        private int okRepoCount;
        private int failedRepoCount;
        private int endpointCount;
        private int uniquePathCount;
        private int modelCount;
        private int uniqueModelCount;
        private int sharedModelCount;
        private int tagCount;
        private int causeCount;
        private int bizMethodCount;

        public int getRepoCount() { return repoCount; }
        public void setRepoCount(int repoCount) { this.repoCount = repoCount; }
        public int getOkRepoCount() { return okRepoCount; }
        public void setOkRepoCount(int okRepoCount) { this.okRepoCount = okRepoCount; }
        public int getFailedRepoCount() { return failedRepoCount; }
        public void setFailedRepoCount(int failedRepoCount) { this.failedRepoCount = failedRepoCount; }
        public int getEndpointCount() { return endpointCount; }
        public void setEndpointCount(int endpointCount) { this.endpointCount = endpointCount; }
        public int getUniquePathCount() { return uniquePathCount; }
        public void setUniquePathCount(int uniquePathCount) { this.uniquePathCount = uniquePathCount; }
        public int getModelCount() { return modelCount; }
        public void setModelCount(int modelCount) { this.modelCount = modelCount; }
        public int getUniqueModelCount() { return uniqueModelCount; }
        public void setUniqueModelCount(int uniqueModelCount) { this.uniqueModelCount = uniqueModelCount; }
        public int getSharedModelCount() { return sharedModelCount; }
        public void setSharedModelCount(int sharedModelCount) { this.sharedModelCount = sharedModelCount; }
        public int getTagCount() { return tagCount; }
        public void setTagCount(int tagCount) { this.tagCount = tagCount; }
        public int getCauseCount() { return causeCount; }
        public void setCauseCount(int causeCount) { this.causeCount = causeCount; }
        public int getBizMethodCount() { return bizMethodCount; }
        public void setBizMethodCount(int bizMethodCount) { this.bizMethodCount = bizMethodCount; }
    }

    /** 感知来源与命名中心状态。 */
    public static class DiscoveryInfo {
        private int configuredRepoCount;
        private boolean includeSelf;
        private boolean namingEnabled;
        private String namingServerAddr = "";
        private boolean namingFailed;
        private String namingError = "";

        public int getConfiguredRepoCount() { return configuredRepoCount; }
        public void setConfiguredRepoCount(int configuredRepoCount) { this.configuredRepoCount = configuredRepoCount; }
        public boolean isIncludeSelf() { return includeSelf; }
        public void setIncludeSelf(boolean includeSelf) { this.includeSelf = includeSelf; }
        public boolean isNamingEnabled() { return namingEnabled; }
        public void setNamingEnabled(boolean namingEnabled) { this.namingEnabled = namingEnabled; }
        public String getNamingServerAddr() { return namingServerAddr; }
        public void setNamingServerAddr(String namingServerAddr) { this.namingServerAddr = namingServerAddr; }
        public boolean isNamingFailed() { return namingFailed; }
        public void setNamingFailed(boolean namingFailed) { this.namingFailed = namingFailed; }
        public String getNamingError() { return namingError; }
        public void setNamingError(String namingError) { this.namingError = namingError; }
    }

    /** 单仓资产摘要。 */
    public static class RepoAsset {
        private String name;
        private String baseUrl;
        private String source;
        private String status;
        private String error;
        private String title;
        private String version;
        private String openapi;
        private String artifactId;
        private String repoInfoName;
        private String gitCommit;
        private String gitBranch;
        private String specUrl;
        private String fetchedAt;
        private long latencyMs;
        private int endpointCount;
        private int pathCount;
        private int modelCount;
        private int tagCount;
        private int causeCount;
        private int bizMethodCount;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getSource() { return source; }
        public void setSource(String source) { this.source = source; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getError() { return error; }
        public void setError(String error) { this.error = error; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getVersion() { return version; }
        public void setVersion(String version) { this.version = version; }
        public String getOpenapi() { return openapi; }
        public void setOpenapi(String openapi) { this.openapi = openapi; }
        public String getArtifactId() { return artifactId; }
        public void setArtifactId(String artifactId) { this.artifactId = artifactId; }
        public String getRepoInfoName() { return repoInfoName; }
        public void setRepoInfoName(String repoInfoName) { this.repoInfoName = repoInfoName; }
        public String getGitCommit() { return gitCommit; }
        public void setGitCommit(String gitCommit) { this.gitCommit = gitCommit; }
        public String getGitBranch() { return gitBranch; }
        public void setGitBranch(String gitBranch) { this.gitBranch = gitBranch; }
        public String getSpecUrl() { return specUrl; }
        public void setSpecUrl(String specUrl) { this.specUrl = specUrl; }
        public String getFetchedAt() { return fetchedAt; }
        public void setFetchedAt(String fetchedAt) { this.fetchedAt = fetchedAt; }
        public long getLatencyMs() { return latencyMs; }
        public void setLatencyMs(long latencyMs) { this.latencyMs = latencyMs; }
        public int getEndpointCount() { return endpointCount; }
        public void setEndpointCount(int endpointCount) { this.endpointCount = endpointCount; }
        public int getPathCount() { return pathCount; }
        public void setPathCount(int pathCount) { this.pathCount = pathCount; }
        public int getModelCount() { return modelCount; }
        public void setModelCount(int modelCount) { this.modelCount = modelCount; }
        public int getTagCount() { return tagCount; }
        public void setTagCount(int tagCount) { this.tagCount = tagCount; }
        public int getCauseCount() { return causeCount; }
        public void setCauseCount(int causeCount) { this.causeCount = causeCount; }
        public int getBizMethodCount() { return bizMethodCount; }
        public void setBizMethodCount(int bizMethodCount) { this.bizMethodCount = bizMethodCount; }
    }

    /** 标签聚合。 */
    public static class TagStat {
        private String name;
        private int count;
        private int repoCount;
        private List<String> repos = new ArrayList<>();

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public int getCount() { return count; }
        public void setCount(int count) { this.count = count; }
        public int getRepoCount() { return repoCount; }
        public void setRepoCount(int repoCount) { this.repoCount = repoCount; }
        public List<String> getRepos() { return repos; }
        public void setRepos(List<String> repos) { this.repos = repos; }
    }

    /** 单个接口资产。 */
    public static class EndpointAsset {
        private String repo;
        private String baseUrl;
        private String method;
        private String path;
        private String summary;
        private String description;
        private String operationId;
        private List<String> tags = new ArrayList<>();
        private String operationType;
        private Boolean idempotent;
        private boolean deprecated;
        private int parameterCount;
        private boolean hasRequestBody;
        private List<String> responseCodes = new ArrayList<>();

        public String getRepo() { return repo; }
        public void setRepo(String repo) { this.repo = repo; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getMethod() { return method; }
        public void setMethod(String method) { this.method = method; }
        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
        public String getSummary() { return summary; }
        public void setSummary(String summary) { this.summary = summary; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }
        public String getOperationId() { return operationId; }
        public void setOperationId(String operationId) { this.operationId = operationId; }
        public List<String> getTags() { return tags; }
        public void setTags(List<String> tags) { this.tags = tags; }
        public String getOperationType() { return operationType; }
        public void setOperationType(String operationType) { this.operationType = operationType; }
        public Boolean getIdempotent() { return idempotent; }
        public void setIdempotent(Boolean idempotent) { this.idempotent = idempotent; }
        public boolean isDeprecated() { return deprecated; }
        public void setDeprecated(boolean deprecated) { this.deprecated = deprecated; }
        public int getParameterCount() { return parameterCount; }
        public void setParameterCount(int parameterCount) { this.parameterCount = parameterCount; }
        public boolean isHasRequestBody() { return hasRequestBody; }
        public void setHasRequestBody(boolean hasRequestBody) { this.hasRequestBody = hasRequestBody; }
        public List<String> getResponseCodes() { return responseCodes; }
        public void setResponseCodes(List<String> responseCodes) { this.responseCodes = responseCodes; }
    }

    /** 单个数据模型资产。 */
    public static class ModelAsset {
        private String repo;
        private String code;
        private String name;
        private String module;
        private String description;
        private int fieldCount;
        private int sharedRepoCount;
        private List<String> sharedRepos = new ArrayList<>();
        private List<ModelFieldAsset> fields = new ArrayList<>();

        public String getRepo() { return repo; }
        public void setRepo(String repo) { this.repo = repo; }
        public String getCode() { return code; }
        public void setCode(String code) { this.code = code; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getModule() { return module; }
        public void setModule(String module) { this.module = module; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }
        public int getFieldCount() { return fieldCount; }
        public void setFieldCount(int fieldCount) { this.fieldCount = fieldCount; }
        public int getSharedRepoCount() { return sharedRepoCount; }
        public void setSharedRepoCount(int sharedRepoCount) { this.sharedRepoCount = sharedRepoCount; }
        public List<String> getSharedRepos() { return sharedRepos; }
        public void setSharedRepos(List<String> sharedRepos) { this.sharedRepos = sharedRepos; }
        public List<ModelFieldAsset> getFields() { return fields; }
        public void setFields(List<ModelFieldAsset> fields) { this.fields = fields; }
    }

    /** 模型字段资产。 */
    public static class ModelFieldAsset {
        private String name;
        private String fieldName;
        private String type;
        private String description;
        private String refModel;
        private String dictCode;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getFieldName() { return fieldName; }
        public void setFieldName(String fieldName) { this.fieldName = fieldName; }
        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }
        public String getRefModel() { return refModel; }
        public void setRefModel(String refModel) { this.refModel = refModel; }
        public String getDictCode() { return dictCode; }
        public void setDictCode(String dictCode) { this.dictCode = dictCode; }
    }

    /** 历史快照元数据。 */
    public static class HistoryEntry {
        private String id;
        private String generatedAt;
        private int repoCount;
        private int endpointCount;
        private int modelCount;
        private long createdAt;

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getGeneratedAt() { return generatedAt; }
        public void setGeneratedAt(String generatedAt) { this.generatedAt = generatedAt; }
        public int getRepoCount() { return repoCount; }
        public void setRepoCount(int repoCount) { this.repoCount = repoCount; }
        public int getEndpointCount() { return endpointCount; }
        public void setEndpointCount(int endpointCount) { this.endpointCount = endpointCount; }
        public int getModelCount() { return modelCount; }
        public void setModelCount(int modelCount) { this.modelCount = modelCount; }
        public long getCreatedAt() { return createdAt; }
        public void setCreatedAt(long createdAt) { this.createdAt = createdAt; }
    }

    /** 两份历史快照的差异。 */
    public static class DiffResult {
        private String fromId = "";
        private String toId = "";
        private String fromGeneratedAt = "";
        private String toGeneratedAt = "";
        private String message = "";
        private List<String> addedEndpoints = new ArrayList<>();
        private List<String> removedEndpoints = new ArrayList<>();
        private List<String> changedEndpoints = new ArrayList<>();
        private List<String> addedModels = new ArrayList<>();
        private List<String> removedModels = new ArrayList<>();
        private List<String> changedModels = new ArrayList<>();

        public String getFromId() { return fromId; }
        public void setFromId(String fromId) { this.fromId = fromId; }
        public String getToId() { return toId; }
        public void setToId(String toId) { this.toId = toId; }
        public String getFromGeneratedAt() { return fromGeneratedAt; }
        public void setFromGeneratedAt(String fromGeneratedAt) { this.fromGeneratedAt = fromGeneratedAt; }
        public String getToGeneratedAt() { return toGeneratedAt; }
        public void setToGeneratedAt(String toGeneratedAt) { this.toGeneratedAt = toGeneratedAt; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
        public List<String> getAddedEndpoints() { return addedEndpoints; }
        public void setAddedEndpoints(List<String> addedEndpoints) { this.addedEndpoints = addedEndpoints; }
        public List<String> getRemovedEndpoints() { return removedEndpoints; }
        public void setRemovedEndpoints(List<String> removedEndpoints) { this.removedEndpoints = removedEndpoints; }
        public List<String> getChangedEndpoints() { return changedEndpoints; }
        public void setChangedEndpoints(List<String> changedEndpoints) { this.changedEndpoints = changedEndpoints; }
        public List<String> getAddedModels() { return addedModels; }
        public void setAddedModels(List<String> addedModels) { this.addedModels = addedModels; }
        public List<String> getRemovedModels() { return removedModels; }
        public void setRemovedModels(List<String> removedModels) { this.removedModels = removedModels; }
        public List<String> getChangedModels() { return changedModels; }
        public void setChangedModels(List<String> changedModels) { this.changedModels = changedModels; }
    }

    /** 服务端分页结果。 */
    public static class Page<T> {
        private List<T> items = new ArrayList<>();
        private int total;
        private int offset;
        private int limit;
        public List<T> getItems() { return items; }
        public void setItems(List<T> items) { this.items = items; }
        public int getTotal() { return total; }
        public void setTotal(int total) { this.total = total; }
        public int getOffset() { return offset; }
        public void setOffset(int offset) { this.offset = offset; }
        public int getLimit() { return limit; }
        public void setLimit(int limit) { this.limit = limit; }
    }
}
