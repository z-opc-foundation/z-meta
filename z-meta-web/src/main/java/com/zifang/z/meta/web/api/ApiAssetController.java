package com.zifang.z.meta.web.api;

import com.zifang.util.core.meta.Result;
import com.zifang.z.meta.api.annotation.BizApi;
import com.zifang.z.meta.web.asset.ApiAssetModels;
import com.zifang.z.meta.web.asset.ApiAssetService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 跨仓 OpenAPI 资产归纳控制器。
 *
 * <p>meta 侧主动感知本进程、显式配置仓库与 Z-Config 命名中心注册的所有仓，
 * 抓取各自的 OpenAPI 文档并归纳成统一资产台账：仓库摘要、接口清单、数据模型、标签分布与遗留问题。</p>
 */
@RestController
@RequestMapping("/api/meta/assets")
@ConditionalOnProperty(prefix = "z.meta.assets", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ApiAssetController {

    private final ApiAssetService apiAssetService;

    public ApiAssetController(ApiAssetService apiAssetService) {
        this.apiAssetService = apiAssetService;
    }

    /**
     * 跨仓资产总览：仓库摘要、全局汇总、方法分布、标签分布与感知来源状态。
     *
     * @return 资产总览
     */
    @GetMapping("/overview")
    @BizApi(summary = "跨仓 API 资产总览", description = "跨仓 API 资产总览：仓库摘要、全局汇总、方法分布、标签分布与感知来源状态。", tags = { "z-meta" })
    public Result<ApiAssetModels.Overview> overview() {
        return Result.success(apiAssetService.overview());
    }

    /**
     * 已感知仓库清单。
     *
     * @return 仓库资产摘要列表
     */
    @GetMapping("/repos")
    @BizApi(summary = "已感知仓库清单", description = "已感知仓库清单。", tags = { "z-meta" })
    public Result<List<ApiAssetModels.RepoAsset>> repos() {
        return Result.success(apiAssetService.repos());
    }

    /**
     * 跨仓接口资产清单，可按仓库 / 方法 / 标签 / 关键词过滤。
     *
     * @param repo    仓库名（可选）
     * @param method  HTTP 方法（可选）
     * @param tag     标签（可选）
     * @param keyword 关键词（可选）
     * @return 接口资产列表
     */
    @GetMapping("/endpoints")
    @BizApi(summary = "跨仓接口资产清单", description = "跨仓接口资产清单，可按仓库 / 方法 / 标签 / 关键词过滤。", tags = { "z-meta" })
    public Result<List<ApiAssetModels.EndpointAsset>> endpoints(
            @RequestParam(required = false) String repo,
            @RequestParam(required = false) String method,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) String keyword) {
        return Result.success(apiAssetService.endpoints(repo, method, tag, keyword));
    }

    /**
     * 跨仓数据模型资产清单，可按仓库 / 关键词过滤。
     *
     * @param repo    仓库名（可选）
     * @param keyword 关键词（可选）
     * @return 数据模型资产列表
     */
    @GetMapping("/models")
    @BizApi(summary = "跨仓数据模型资产清单", description = "跨仓数据模型资产清单，可按仓库 / 关键词过滤。", tags = { "z-meta" })
    public Result<List<ApiAssetModels.ModelAsset>> models(
            @RequestParam(required = false) String repo,
            @RequestParam(required = false) String keyword) {
        return Result.success(apiAssetService.models(repo, keyword));
    }

    /**
     * 服务端分页查询接口资产清单。
     */
    @GetMapping("/endpoints/page")
    @BizApi(summary = "分页查询跨仓接口资产", description = "支持仓库/方法/标签/关键词过滤与 offset/limit 服务端分页。", tags = { "z-meta" })
    public Result<ApiAssetModels.Page<ApiAssetModels.EndpointAsset>> endpointsPage(
            @RequestParam(required = false) String repo,
            @RequestParam(required = false) String method,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "100") int limit) {
        return Result.success(apiAssetService.endpointsPage(repo, method, tag, keyword, offset, limit));
    }

    /**
     * 服务端分页查询数据模型资产清单。
     */
    @GetMapping("/models/page")
    @BizApi(summary = "分页查询跨仓数据模型资产", description = "支持仓库/关键词过滤与 offset/limit 服务端分页。", tags = { "z-meta" })
    public Result<ApiAssetModels.Page<ApiAssetModels.ModelAsset>> modelsPage(
            @RequestParam(required = false) String repo,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "100") int limit) {
        return Result.success(apiAssetService.modelsPage(repo, keyword, offset, limit));
    }

    /**
     * 强制刷新资产快照（忽略 TTL 缓存重新感知各仓）。
     *
     * @return 刷新后的资产总览
     */
    @PostMapping("/refresh")
    @BizApi(summary = "强制刷新跨仓资产快照", description = "强制刷新资产快照（忽略 TTL 缓存重新感知各仓）。", tags = { "z-meta" })
    public Result<ApiAssetModels.Overview> refresh() {
        return Result.success(apiAssetService.refresh());
    }

    /**
     * 历史快照列表（最新在前）。
     *
     * @return 快照元数据列表
     */
    @GetMapping("/history")
    @BizApi(summary = "跨仓资产历史快照列表", description = "列出持久化的历史资产快照元数据（最新在前）。", tags = { "z-meta" })
    public Result<List<ApiAssetModels.HistoryEntry>> history() {
        return Result.success(apiAssetService.history());
    }

    /**
     * 对比两份历史快照；不传参数时对比最新一份与它的上一份。
     *
     * @param from 源快照 ID（可选）
     * @param to   目标快照 ID（可选）
     * @return 接口与模型差异
     */
    @GetMapping("/diff")
    @BizApi(summary = "跨仓资产快照差异", description = "对比两份历史快照的接口与模型差异；缺省对比最新两份。", tags = { "z-meta" })
    public Result<ApiAssetModels.DiffResult> diff(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return Result.success(apiAssetService.diff(from, to));
    }

    /**
     * 按接口契约校验实际请求/响应 JSON。
     *
     * @param request 校验请求：repo、method、path、status、body、requestBody
     * @return 校验结果与错误路径
     */
    @PostMapping("/contract/validate")
    @BizApi(summary = "接口契约校验", description = "按归纳出的 OpenAPI schema 校验实际响应体（及可选请求体）。", tags = { "z-meta" })
    public Result<ApiAssetModels.ContractValidationResult> validateContract(
            @RequestBody Map<String, Object> request) {
        return Result.success(apiAssetService.validateContract(request));
    }

    /**
     * API 安全检查清单：鉴权、敏感路由、敏感字段、输入校验、幂等性与人工检查项。
     *
     * @param repo 仓库名（可选，缺省全量）
     * @return 安全检查报告
     */
    @GetMapping("/security")
    @BizApi(summary = "API 安全检查清单", description = "基于接口与模型 schema 输出安全检查项、证据与人工检查清单。", tags = { "z-meta" })
    public Result<ApiAssetModels.SecurityReport> security(
            @RequestParam(required = false) String repo) {
        return Result.success(apiAssetService.securityReport(repo));
    }

    /**
     * 导出当前资产快照（总览 + 接口 + 模型）。
     *
     * @return 可下载的完整 JSON 快照
     */
    @GetMapping("/export")
    @BizApi(summary = "导出跨仓资产快照", description = "导出当前资产总览、接口与模型全量 JSON。", tags = { "z-meta" })
    public Result<Map<String, Object>> export() {
        return Result.success(apiAssetService.export());
    }
}
