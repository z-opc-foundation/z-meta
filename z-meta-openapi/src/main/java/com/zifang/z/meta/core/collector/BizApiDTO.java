package com.zifang.z.meta.core.collector;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 接口端点契约元数据。
 *
 * @author zifang
 * @since 1.1.0
 */
public class BizApiDTO {

    /** 完整路径（含类级前缀）。 */
    private String path;

    /** HTTP 方法。 */
    private String httpMethod;

    /** 摘要。 */
    private String summary;

    /** 说明。 */
    private String description;

    /** 业务标签。 */
    private List<String> tags = new ArrayList<>();

    /** 响应内容类型。 */
    private String produces;

    /** 是否废弃。 */
    private boolean deprecated;

    /** 所属类全限定名。 */
    private String declaringClass;

    /** 方法名。 */
    private String methodName;

    /** 业务操作类型（来自 @BizMethod）。 */
    private String operationType;

    /** 是否幂等（来自 @BizMethod）。 */
    private Boolean idempotent;

    /** Java 返回类型全名。 */
    private String returnType;

    /** 响应 schema（由返回类型解析生成）。 */
    private Map<String, Object> responseSchema = new LinkedHashMap<>();

    /** 入参。 */
    private List<BizParamDTO> params = new ArrayList<>();

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getHttpMethod() {
        return httpMethod;
    }

    public void setHttpMethod(String httpMethod) {
        this.httpMethod = httpMethod;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public List<String> getTags() {
        return tags;
    }

    public void setTags(List<String> tags) {
        this.tags = tags == null ? new ArrayList<>() : tags;
    }

    public String getProduces() {
        return produces;
    }

    public void setProduces(String produces) {
        this.produces = produces;
    }

    public boolean isDeprecated() {
        return deprecated;
    }

    public void setDeprecated(boolean deprecated) {
        this.deprecated = deprecated;
    }

    public String getDeclaringClass() {
        return declaringClass;
    }

    public void setDeclaringClass(String declaringClass) {
        this.declaringClass = declaringClass;
    }

    public String getMethodName() {
        return methodName;
    }

    public void setMethodName(String methodName) {
        this.methodName = methodName;
    }

    public String getOperationType() {
        return operationType;
    }

    public void setOperationType(String operationType) {
        this.operationType = operationType;
    }

    public Boolean getIdempotent() {
        return idempotent;
    }

    public void setIdempotent(Boolean idempotent) {
        this.idempotent = idempotent;
    }

    public String getReturnType() {
        return returnType;
    }

    public void setReturnType(String returnType) {
        this.returnType = returnType;
    }

    public Map<String, Object> getResponseSchema() {
        return responseSchema;
    }

    public void setResponseSchema(Map<String, Object> responseSchema) {
        this.responseSchema = responseSchema == null ? new LinkedHashMap<>() : responseSchema;
    }

    public List<BizParamDTO> getParams() {
        return params;
    }

    public void setParams(List<BizParamDTO> params) {
        this.params = params == null ? new ArrayList<>() : params;
    }
}
